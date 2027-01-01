package dev.armyja.cindylite.ui

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.text.input.TextFieldValue
import dev.armyja.cindylite.R
import dev.armyja.cindylite.explain
import dev.armyja.cindylite.im.ChatMember
import dev.armyja.cindylite.tasks.Buddy
import dev.armyja.cindylite.tasks.BuddyReference
import dev.armyja.cindylite.tasks.canReference
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class BuddyInput(
    val scope: Any?,
    val references: List<BuddyReference>,
    val load: suspend () -> List<Buddy>,
    val update: (String, List<BuddyReference>) -> Unit
)

internal val buddyReferenceSaver = listSaver<List<BuddyReference>, Any>(
    save = { tags -> tags.flatMap { listOf(it.start, it.end, it.id, it.name) } },
    restore = { flat -> flat.chunked(4).map { BuddyReference(it[0] as Int, it[1] as Int, it[2] as String, it[3] as String) } }
)

private fun buddyMember(id: String, name: String) = ChatMember(id, name.trim(), "bot", false, "")

@Composable
internal fun rememberComposerEditor(draft: String, input: BuddyInput?): GroupEditor {
    val owner = remember(input?.scope) { mutableStateOf<GroupEditor?>(null) }
    val restored = remember(input?.references) { input?.references.orEmpty().map {
        GroupMention(buddyMember(it.id, it.name), it.start, it.end)
    } }
    val current = owner.value
    if (current != null && current.value.text == draft && current.mentions == restored) return current
    val editor = GroupEditor(draft, emptyList(), restored)
    SideEffect { owner.value = editor }
    return editor
}

internal fun GroupEditor.publishBuddy(input: BuddyInput) {
    input.update(value.text, mentions.map { BuddyReference(it.start, it.end, it.member.id, it.member.name.trim()) })
}

internal fun GroupEditor.edit(next: TextFieldValue, input: BuddyInput?, plain: (String) -> Unit) {
    if (!update(next, input != null)) return
    if (input == null) plain(next.text) else publishBuddy(input)
}

/** A single roster read while the picker is visible. Further keystrokes only filter locally. */
@Composable
internal fun BuddySuggestions(editor: GroupEditor, input: BuddyInput) {
    var roster by remember(editor) { mutableStateOf(emptyList<Buddy>()) }
    val members = remember(roster) { roster.map { buddyMember(it.id, it.name) } }
    val query = editor.query(members) ?: return
    val avatars = remember(roster) { roster.associate { it.id to it.avatar } }
    var retry by remember(editor) { mutableIntStateOf(0) }
    var loading by remember(editor, retry) { mutableStateOf(true) }
    var error by remember(editor, retry) { mutableStateOf<String?>(null) }
    LaunchedEffect(editor, retry) {
        try {
            val result = input.load()
            currentCoroutineContext().ensureActive()
            roster = result.filter { it.canReference() }.distinctBy { it.id }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            roster = emptyList()
            error = explain(e)
        }
        loading = false
    }
    MemberSuggestions(members, avatars, query.query, loading, error, !loading, R.string.buddy_reference_empty,
        { retry++ }, editor::dismiss) { member ->
        if (editor.insert(member, members)) editor.publishBuddy(input)
    }
}
