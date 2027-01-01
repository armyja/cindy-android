@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.armyja.cindylite.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.R
import dev.armyja.cindylite.im.ChatLine
import dev.armyja.cindylite.im.ChatReaction
import dev.armyja.cindylite.im.Reactor
import dev.armyja.cindylite.im.groupEmoji
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException

internal class GroupMenu {
    var anchor by mutableStateOf<IntOffset?>(null)
    var picker by mutableStateOf(false)
    var inspect by mutableStateOf<String?>(null)
    fun open() { anchor = IntOffset.Zero }
}

/** Observe a hold on text or an attachment without stealing plain taps, links or scrolling. */
@Composable
internal fun Modifier.groupPress(menu: GroupMenu?): Modifier {
    if (menu == null) return this
    val haptics = LocalHapticFeedback.current
    return pointerInput(menu) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            menu.anchor = held.position.round()
            do {
                val event = awaitPointerEvent()
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }.semantics { onLongClick(tr(R.string.group_actions)) { menu.open(); true } }
}

@Composable
private fun EmojiChoice(emoji: String, active: Boolean, modifier: Modifier, press: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.clip(CircleShape).then(if (active) Modifier.background(colors.primaryContainer) else Modifier)
        .semantics { selected = active }.clickable(role = Role.Button, onClick = press),
        contentAlignment = Alignment.Center) {
        Text(emoji, fontSize = 21.sp, maxLines = 1)
    }
}

@Composable
internal fun GroupMenuOverlay(
    state: Conversations, line: ChatLine, menu: GroupMenu, actions: Map<Int, () -> Unit>,
    select: (() -> Unit)?
) {
    val colors = MaterialTheme.colorScheme
    val anchor = menu.anchor
    if (anchor == null && !menu.picker && menu.inspect == null) return
    val canReact = state.canReact(line)
    val reactions = state.reactions.shown(line)
    fun toggle(emoji: String) {
        menu.anchor = null
        menu.picker = false
        state.reactions.toggle(line, emoji)
    }
    if (anchor != null) Box(Modifier.absoluteOffset { anchor }) {
        LiteDropdownMenu(true, { menu.anchor = null }, Modifier.widthIn(max = 306.dp),
            shape = RoundedCornerShape(20.dp)) {
            if (canReact) {
                Row(Modifier.padding(horizontal = 6.dp).horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically) {
                    for (emoji in state.reactions.quick) EmojiChoice(emoji,
                        reactions.any { it.emoji == emoji && it.me }, Modifier.size(42.dp)) { toggle(emoji) }
                    IconButton({ menu.anchor = null; menu.picker = true }, Modifier.size(42.dp)) {
                        Icon(Icons.Rounded.Add, tr(R.string.group_more_reactions), Modifier.size(21.dp))
                    }
                }
                HorizontalDivider(Modifier.padding(horizontal = 10.dp, vertical = 3.dp))
            }
            for ((label, action) in actions) {
                if (label == R.string.group_delete) continue
                DropdownMenuItem(text = { Text(tr(label)) }, onClick = { menu.anchor = null; action() })
            }
            if (select != null) DropdownMenuItem(text = { Text(tr(R.string.group_select_text)) },
                onClick = { menu.anchor = null; select() })
            actions[R.string.group_delete]?.let { remove ->
                DropdownMenuItem(text = { Text(tr(R.string.group_delete), color = colors.error) },
                    onClick = { menu.anchor = null; remove() })
            }
        }
    }
    if (menu.picker && canReact) LiteModalBottomSheet(onDismissRequest = { menu.picker = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(10.dp, 0.dp, 10.dp, 18.dp)) {
            for (row in groupEmoji.chunked(6)) Row(Modifier.fillMaxWidth()) {
                for (emoji in row) EmojiChoice(emoji, reactions.any { it.emoji == emoji && it.me },
                    Modifier.weight(1f).height(48.dp)) { toggle(emoji) }
            }
        }
    }
    val current = menu.inspect
    if (current != null && reactions.isNotEmpty()) {
        val selected = reactions.firstOrNull { it.emoji == current } ?: reactions.first()
        ReactionMembers(state, line, reactions, selected, { menu.inspect = it }, { menu.inspect = null })
    }
}

@Composable
internal fun GroupReactionRow(state: Conversations, line: ChatLine, menu: GroupMenu) {
    val reactions = state.reactions.shown(line)
    val failed = state.reactions.failed == line.id
    if (reactions.isEmpty() && !failed) return
    val colors = MaterialTheme.colorScheme
    val visible = if (reactions.size > 4) 3 else reactions.size
    val align = if (line.mine) Alignment.End else Alignment.Start
    FlowRow(Modifier.fillMaxWidth().padding(bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, align), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        for (reaction in reactions.take(visible)) {
            val emoji = reaction.emoji
            val active = reaction.me
            Text("$emoji ${reaction.count}", Modifier.clip(CircleShape)
                .background(if (active) colors.primaryContainer else colors.surfaceContainerHigh)
                .semantics { selected = active }
                .combinedClickable(role = Role.Button, onClick = {
                    if (state.canReact(line)) state.reactions.toggle(line, emoji)
                    else menu.inspect = emoji
                }, onLongClickLabel = tr(R.string.group_reactors), onLongClick = { menu.inspect = emoji })
                .padding(horizontal = 10.dp, vertical = 5.dp),
                style = MaterialTheme.typography.labelLarge,
                color = if (active) colors.onPrimaryContainer else colors.onSurface)
        }
        if (visible < reactions.size) Text("+${reactions.size - visible}", Modifier
            .clip(CircleShape).background(colors.surfaceContainerHigh)
            .clickable { menu.inspect = reactions[visible].emoji }.padding(10.dp, 5.dp),
            style = MaterialTheme.typography.labelLarge)
        if (failed) Text(tr(R.string.group_reaction_failed), color = colors.error,
            style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun ReactionMembers(
    state: Conversations, line: ChatLine, reactions: List<ChatReaction>, selected: ChatReaction,
    choose: (String) -> Unit, dismiss: () -> Unit
) {
    var members by remember(line.id, selected.emoji, selected.count) { mutableStateOf<List<Reactor>?>(null) }
    var failed by remember(line.id, selected.emoji, selected.count) { mutableStateOf(false) }
    LaunchedEffect(line.id, selected.emoji, selected.count) {
        try {
            members = state.reactors(line, selected.emoji)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        }
    }
    LiteModalBottomSheet(onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().heightIn(max = 388.dp).padding(horizontal = 16.dp)) {
            Text(tr(R.string.group_reactors), style = MaterialTheme.typography.titleMedium)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (item in reactions) FilterChip(selected = item.emoji == selected.emoji,
                    onClick = { choose(item.emoji) }, label = { Text("${item.emoji} ${item.count}") })
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(min = 96.dp),
                contentPadding = PaddingValues(bottom = 16.dp)) {
                if (failed || members?.isEmpty() == true) item {
                    Text(tr(if (failed) R.string.group_reactors_failed else R.string.group_reactors_empty))
                }
                items(members.orEmpty(), key = { it.id }) { person ->
                    val member = person.member
                    val name = when {
                        member == null -> tr(R.string.group_reactor_left)
                        member.mine -> tr(R.string.chat_me)
                        else -> member.name
                    }
                    Text(name, Modifier.padding(vertical = 8.dp))
                }
                if (selected.count > 100 && members != null) item { Text(tr(R.string.group_reactors_limit)) }
            }
        }
    }
}
