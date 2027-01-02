package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.taskLink
import dev.armyja.cindylite.tr

// A task can contain synthetic user-role rows. Trust only the verified owner inputs.
// Private conversations map the authenticated author's own rows to the user role.
internal fun Part.hasOwnMenu(direct: Boolean, task: Boolean): Boolean =
    first && role == "user" && automation == null && !key.startsWith("pending/") &&
        (direct || task && ownTaskInput)

// Keep existing mentions at their original offsets. Never truncate or send a draft.
internal fun quotedDraft(draft: String, body: String, direct: Boolean): String? {
    if (body.isBlank()) return null
    if (direct && (draft.length > 16_000 || body.length > 16_000)) return null
    val next = buildString {
        append(draft)
        if (draft.isNotEmpty() && !draft.endsWith('\n')) append('\n')
        body.trim().lineSequence().forEach { append("> ").append(it).append('\n') }
    }
    return next.takeUnless { direct && it.codePointCount(0, it.length) > 8_000 }
}

@Composable
internal fun OwnMessageMenu(
    part: Part, room: Conversations?, controller: LiteModel?,
    snapshot: () -> MessageSelection, show: (MessageSelection, Revision?) -> Unit
) {
    val id = part.key.substringBeforeLast('/')
    OwnMessageDropdown(part.key, part.client) {
        val selection = snapshot()
        val vm = controller?.takeIf { room == null && !it.readingBuddy }
        val task = vm?.selected
        val device = vm?.computer?.id
        val link = if (task != null && device != null && part.client.isNotBlank()) {
            taskLink(task.id, device, part.client)
        } else null
        val options = if (vm != null && task?.archived == false) revisionOptions(vm, selection, vm.hasOlder)
            else emptySet()
        val text = selection.text.ifBlank {
            part.cloudImages.joinToString("\n") { "📎 " + (part.mediaLabels[it] ?: tr(R.string.lite_attachment)) }
        }
        val draft = when {
            room != null && room.canQuoteOwn(id) -> room.draft
            vm != null && task?.archived == false && !vm.sending -> vm.draft
            else -> null
        }
        val quote = draft?.let { quotedDraft(it, text, room != null) }
        val append: (() -> Unit)? = if (quote == null) null else ({
            if (room != null && room.canQuoteOwn(id) && room.draft == draft) room.draft = quote
            else if (vm != null && task != null && vm.computer?.id == device && !vm.sending && vm.draft == draft) {
                vm.editTaskInput(task.id, quote, vm.taskReferences(task.id))
            }
        })
        OwnMessageActions(link, options, append) { action ->
            show(if (text == selection.text) selection else MessageSelection(text, null, "", true), action)
        }
    }
}

internal class OwnMessageActions(
    val link: String?, val revisions: Set<Revision>, val quote: (() -> Unit)?,
    val select: (Revision?) -> Unit
)

// Look up the full message and current revision permissions only while the menu is open.
@Composable
internal fun OwnMessageDropdown(row: String, client: String, actions: () -> OwnMessageActions) {
    var expanded by remember(row, client) { mutableStateOf(false) }
    Box {
        MessageMoreButton(outgoing = true) { expanded = true }
        if (!expanded) return@Box
        val context = LocalContext.current
        val items = actions()
        @Composable
        fun Item(label: Int, action: () -> Unit) {
            DropdownMenuItem(text = { Text(tr(label)) }, onClick = {
                expanded = false
                action()
            })
        }
        LiteDropdownMenu(true, { expanded = false }, shape = RoundedCornerShape(16.dp)) {
            items.quote?.let { Item(R.string.selection_quote, it) }
            Item(R.string.group_select_text) { items.select(null) }
            items.link?.let { link -> Item(R.string.selection_message_link) { copyMessage(context, link) } }
            if (Revision.FORK in items.revisions) Item(R.string.selection_fork) { items.select(Revision.FORK) }
            if (Revision.EDIT in items.revisions) Item(R.string.selection_edit) { items.select(Revision.EDIT) }
        }
    }
}
