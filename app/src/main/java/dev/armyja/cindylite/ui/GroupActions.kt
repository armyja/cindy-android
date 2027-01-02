package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.R
import dev.armyja.cindylite.im.ChatLine
import dev.armyja.cindylite.tasks.previewLine
import dev.armyja.cindylite.tr

@Composable
internal fun RoomHeader(state: Conversations, back: () -> Unit, refresh: () -> Unit) {
    val room = state.target ?: return
    if (room.group != null) androidx.lifecycle.compose.LifecycleStartEffect(state, room.key) {
        state.ensureMembers()
        onStopOrDispose { }
    }
    state.thread?.let {
        GroupThreadHeader(it, back, state)
        return
    }
    if (room.actor != null) {
        BuddyRoomHeader(state, back)
        return
    }
    var browsing by remember(room.key) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.wb_back)) }
        room.group?.let { original ->
            val group = state.currentGroups.firstOrNull { it.id == original.id } ?: original
            GroupAvatar(group.name, group.avatar, state.snippet(group)?.faces.orEmpty(), 28.dp)
            Spacer(Modifier.width(8.dp))
        }
        Text(room.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (room.group != null) IconButton({ browsing = true }, enabled = state.editing == null && !state.sending) {
            Icon(Icons.Rounded.Forum, tr(R.string.group_panel_topics), Modifier.size(21.dp))
        } else {
            IconButton(refresh, enabled = !state.loading && !state.sending) {
                Icon(Icons.Rounded.Refresh, tr(R.string.chat_refresh), Modifier.size(21.dp))
            }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f))
    if (browsing) GroupThreads(state, state::startTopic) { browsing = false }
}

@Composable
internal fun groupActionsWithConfirmation(state: Conversations, line: ChatLine): Map<Int, () -> Unit> {
    var deleting by remember(line.roomId, line.id) { mutableStateOf<ChatLine?>(null) }
    deleting?.let { original ->
        val valid = state.canDelete(original)
        LiteAlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(tr(R.string.group_delete)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(tr(if (valid) R.string.group_delete_confirm else R.string.group_api_delete_changed))
                    GroupQuote(original.author, remember(original) {
                        previewLine(original.text).ifBlank {
                            original.mediaLabels.values.firstOrNull() ?: tr(R.string.lite_attachment)
                        }
                    })
                }
            },
            dismissButton = {
                TextButton({ deleting = null }) { Text(tr(R.string.wb_cancel)) }
            },
            confirmButton = {
                TextButton(onClick = { deleting = null; state.delete(original) }, enabled = valid,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text(tr(R.string.group_delete))
                }
            }
        )
    }
    return groupMessageActions(state, line) { deleting = line }
}

internal fun groupMessageActions(
    state: Conversations, line: ChatLine, requestDelete: (() -> Unit)? = null
): Map<Int, () -> Unit> = buildMap {
    val threadRoot = state.thread == null && line.threadRootId == null
    val topic = state.target?.group?.topicMode == true
    val reply = state.canReply(line)
    if (reply && !(threadRoot && topic)) put(R.string.group_reply) { state.reply(line) }
    if (threadRoot && state.editing == null && !state.sending && (reply || line.replyCount > 0 || topic)) {
        val label = if (line.replyCount > 0 || topic) R.string.group_thread else R.string.group_start
        put(label) { state.openThread(line) }
    }
    if (state.canEdit(line)) put(R.string.group_edit) { state.edit(line) }
    if (requestDelete != null && state.canDelete(line)) put(R.string.group_delete, requestDelete)
}

@Composable
internal fun GroupReplyCount(line: ChatLine, actions: Map<Int, () -> Unit>) {
    val colors = MaterialTheme.colorScheme
    val thread = actions[R.string.group_thread]
    if (thread != null && line.replyCount > 0) {
        Text(replyCount(line.replyCount), Modifier.clickable(role = Role.Button, onClick = thread)
            .padding(horizontal = 5.dp), style = MaterialTheme.typography.labelSmall, color = colors.primary,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun MessageMoreButton(outgoing: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // MoreHoriz uses the middle 16 of its 24 viewport units. At 18dp the
    // outer dot ends 3dp inside the vector. Align the ink with the bubble.
    val icon = if (outgoing) Modifier.offset(x = 3.dp) else Modifier
    Box(Modifier.size(if (outgoing) 18.dp else 36.dp, 22.dp).clickable(role = Role.Button, onClick = open),
        contentAlignment = Alignment.Center) {
        Icon(Icons.Rounded.MoreHoriz, tr(R.string.group_actions), icon.size(18.dp), tint = colors.onSurfaceVariant)
    }
}

@Composable
internal fun GroupQuote(author: String, excerpt: String, modifier: Modifier = Modifier, deleted: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val original = tr(R.string.group_panel_line, author, excerpt)
    val style = MaterialTheme.typography.bodySmall
    // Measure the snapshot only for confirmed tombstones. Never put the original
    // text in selection or accessibility semantics after removal.
    val reserved = if (deleted) {
        val measurer = rememberTextMeasurer()
        Modifier.layout { measurable, constraints ->
            val height = measurer.measure(original, style, TextOverflow.Ellipsis, maxLines = 2,
                constraints = constraints).size.height
            val label = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
            layout(label.width, height) { label.placeRelative(0, 0) }
        }
    } else Modifier
    Box(modifier.padding(vertical = 2.dp).background(colors.surfaceContainer, RoundedCornerShape(6.dp))
        .drawBehind { drawRect(colors.primary, size = Size(3.dp.toPx(), size.height)) }.padding(start = 3.dp)) {
        Text(if (deleted) tr(R.string.group_quote_deleted) else original,
            Modifier.padding(horizontal = 8.dp, vertical = 4.dp).then(reserved),
            style = style, maxLines = if (deleted) 1 else 2, overflow = TextOverflow.Ellipsis,
            color = colors.onSurfaceVariant)
    }
}

@Composable
internal fun GroupComposerContext(state: Conversations) {
    if (state.target?.group == null) return
    val original = state.replyingTo
    if (original != null || state.editing != null || state.composingTopic) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            when {
                state.editing != null -> Text(tr(R.string.group_edit), Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                original != null -> GroupQuote(original.author, remember(original) {
                    previewLine(original.text).ifBlank { original.mediaLabels.values.firstOrNull() ?: tr(R.string.lite_attachment) }
                }, Modifier.weight(1f))
                else -> {
                    val focus = remember { FocusRequester() }
                    val manager = LocalFocusManager.current
                    val title = state.topicTitle
                    BasicTextField(title, { if (it.codePointCount(0, it.length) <= 80) state.topicTitle = it },
                        Modifier.weight(1f).focusRequester(focus), singleLine = true, readOnly = state.sending,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        keyboardActions = KeyboardActions(onNext = { manager.moveFocus(FocusDirection.Next) }),
                        textStyle = MaterialTheme.typography.titleSmall.copy(color = MaterialTheme.colorScheme.onSurface),
                        decorationBox = { input ->
                            Box {
                                if (title.isEmpty()) Text(tr(R.string.group_title),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                                input()
                            }
                        })
                    Text("${title.codePointCount(0, title.length)}/80", style = MaterialTheme.typography.labelSmall)
                    LaunchedEffect(Unit) { focus.requestFocus() }
                }
            }
            IconButton(state::cancelAction, enabled = !state.sending, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Rounded.Close, tr(R.string.wb_cancel), Modifier.size(18.dp))
            }
        }
    }
}
