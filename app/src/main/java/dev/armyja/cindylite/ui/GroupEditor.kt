package dev.armyja.cindylite.ui

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.im.ChatMember

/** Keep the IME selection and composition locally. Switching drafts also resets the
 * editor, so a cancelled edit or a thread cannot inherit another draft's recipients. */
@Composable
internal fun rememberGroupEditor(group: Conversations?, draft: String): GroupEditor {
    val editing = group?.editing?.id
    val recipients = if (editing == null) group?.mentions.orEmpty() else emptyList()
    val owner = remember(group?.target?.key, group?.thread?.id, editing) { mutableStateOf<GroupEditor?>(null) }
    val current = owner.value
    if (current != null && current.matches(draft, recipients)) return current
    val restored = GroupEditor(draft, recipients)
    SideEffect { owner.value = restored }
    return restored
}

internal class GroupEditor(draft: String, recipients: List<ChatMember>) {
    var value by mutableStateOf(TextFieldValue(draft, TextRange(draft.length)))
        private set
    private var tags by mutableStateOf(restoreGroupMentions(draft, recipients))
    private var selected = recipients
    private var dismissed by mutableStateOf(true)

    fun matches(draft: String, members: List<ChatMember>) = value.text == draft && selected == members

    fun query(members: List<ChatMember>): GroupMentionQuery? =
        if (dismissed) null else groupMentionQuery(value, tags, members)

    fun dismiss() { dismissed = true }

    fun change(next: TextFieldValue, group: Conversations?, onDraft: (String) -> Unit) {
        val previous = value
        value = next
        if (next.text == previous.text) return
        if (group?.target?.group == null || group.editing != null) {
            onDraft(next.text)
            return
        }
        val caret = next.selection.end
        val trigger = next.text.getOrNull(caret - 1)
        if (trigger == '@' || trigger == '＠') {
            // Pasting a paragraph ending with an at sign should not summon a picker.
            dismissed = next.text.length - previous.text.length + previous.selection.length != 1
        }
        tags = updateGroupMentions(previous, next, tags)
        publish(group)
    }

    fun choose(group: Conversations, member: ChatMember) {
        if (!group.canMention || member !in group.members || query(group.members) == null) return
        val inserted = insertGroupMention(value, tags, member, group.members)
        value = inserted.value
        tags = inserted.mentions
        dismissed = true
        publish(group)
    }

    private fun publish(group: Conversations) {
        selected = tags.map { it.member }.distinctBy { it.id }
        group.editDraft(value.text, selected)
    }

    @Composable
    fun transformation(color: Color): VisualTransformation {
        val ranges = tags
        return remember(ranges, color) {
            if (ranges.isEmpty()) VisualTransformation.None else VisualTransformation { input ->
                val styled = buildAnnotatedString {
                    append(input)
                    for (tag in ranges) {
                        if (tag.end <= input.length && input.text.startsWith("@" + tag.member.name.trim(), tag.start)) {
                            addStyle(SpanStyle(color = color, fontWeight = FontWeight.Medium), tag.start, tag.end)
                        }
                    }
                }
                TransformedText(styled, OffsetMapping.Identity)
            }
        }
    }
}
