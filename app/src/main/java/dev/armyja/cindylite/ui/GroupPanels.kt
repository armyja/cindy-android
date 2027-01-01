package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.R
import dev.armyja.cindylite.im.ChatLine
import dev.armyja.cindylite.im.ChatThread
import dev.armyja.cindylite.tasks.previewLine
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.first

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupMemberPicker(state: Conversations, onDismiss: () -> Unit) {
    val group = state.target?.group ?: return
    val members = state.members
    val actors = state.actors
    val avatars = remember(actors) { actors.associate { it.id to it.avatar } }
    val selected = remember(state.mentions) { state.mentions.mapTo(hashSetOf()) { it.id } }
    var query by remember(group.id) { mutableStateOf("") }
    val matches = remember(members, query) {
        val filter = query.trim().removePrefix("@")
        members.filter { !it.mine && it.name.contains(filter, ignoreCase = true) }
    }
    LifecycleStartEffect(state, group.id) {
        state.loadMembers()
        onStopOrDispose { }
    }
    LiteModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(query, { query = it.take(120) }, Modifier.weight(1f), singleLine = true,
                shape = RoundedCornerShape(18.dp),
                leadingIcon = { Icon(Icons.Rounded.AlternateEmail, null, Modifier.size(20.dp)) },
                placeholder = { Text(tr(R.string.group_panel_search), maxLines = 1, overflow = TextOverflow.Ellipsis) })
            IconButton(onDismiss) { Icon(Icons.Rounded.Close, tr(R.string.wb_close)) }
        }
        state.membersError?.let { Issue(it) { state.loadMembers() } }
        val scroll = rememberLazyListState()
        LaunchedEffect(query) { scroll.scrollToItem(0) }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), state = scroll,
            contentPadding = PaddingValues(vertical = 8.dp)) {
            if (matches.isEmpty() && state.membersError == null) item {
                PanelNotice(when {
                    state.membersLoading -> R.string.group_panel_loading
                    members.isEmpty() -> R.string.group_panel_no_members
                    else -> R.string.group_panel_no_matches
                })
            }
            items(matches, key = { it.id }) { member ->
                val picked = member.id in selected
                Row(Modifier.fillMaxWidth().clickable(enabled = !picked && state.canMention, role = Role.Button) {
                    state.mention(member)
                    onDismiss()
                }.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    BuddyAvatar(member.name, avatars[member.id], 32.dp)
                    Text(member.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyLarge)
                    val badge = when {
                        member.kind == "bot" -> R.string.lite_buddy
                        member.role == "owner" -> R.string.group_panel_owner
                        member.role == "admin" -> R.string.group_panel_admin
                        else -> null
                    }
                    if (badge != null) Text(tr(badge), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium)
                    if (picked) Icon(Icons.Rounded.Check, tr(R.string.group_panel_selected),
                        Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupThreads(state: Conversations, onNewTopic: () -> Unit, onDismiss: () -> Unit) {
    LiteModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        GroupThreadList(state, onNewTopic, Modifier.weight(1f, fill = false), onDismiss)
    }
}

@Composable
internal fun GroupThreadList(
    state: Conversations,
    onNewTopic: () -> Unit,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null
) {
    val group = state.target?.group ?: return
    val threads = state.threads
    val scroll = rememberLazyListState()
    val canCreate = group.topicMode && state.canPostTopic
    val language = uiLanguageTag()
    val timestamp = remember(language) {
        DateTimeFormatter.ofPattern(tr(R.string.wb_usage_pattern), Locale.forLanguageTag(language))
            .withZone(ZoneId.systemDefault())
    }
    var visible by remember(group.id) { mutableStateOf(false) }
    var retryOlder by remember(group.id) { mutableStateOf(false) }
    fun load(older: Boolean) {
        if (!visible || state.threadsLoading) return
        retryOlder = older
        state.loadThreads(older = older)
    }
    LifecycleStartEffect(state, group.id) {
        visible = true
        load(false)
        onStopOrDispose { visible = false }
    }
    // One automatic read per distinct tail. Repeated or filtered pages require an explicit tap.
    val tail = threads.lastOrNull()?.root?.id
    LaunchedEffect(group.id, tail, visible, state.hasOlderThreads) {
        if (!visible || tail == null || !state.hasOlderThreads) return@LaunchedEffect
        snapshotFlow {
            !state.threadsLoading && state.threadsError == null &&
                (scroll.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1) >= (threads.size - 3).coerceAtLeast(0)
        }.first { it }
        load(true)
    }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(tr(R.string.group_panel_topics), Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (canCreate) TextButton({
                onDismiss?.invoke()
                onNewTopic()
            }, enabled = !state.sending) {
                Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                Text(tr(R.string.group_panel_new))
            }
            IconButton({ load(false) }, enabled = !state.threadsLoading) {
                Icon(Icons.Rounded.Refresh, tr(R.string.wb_refresh), Modifier.size(21.dp))
            }
            if (onDismiss != null) IconButton(onDismiss) { Icon(Icons.Rounded.Close, tr(R.string.wb_close)) }
        }
        val error = state.threadsError
        if (error != null) Issue(error) { load(retryOlder) }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = onDismiss == null), state = scroll,
            contentPadding = PaddingValues(bottom = 10.dp)) {
            if (threads.isEmpty() && error == null) item {
                PanelNotice(when {
                    state.threadsLoading -> R.string.group_panel_loading
                    group.topicMode -> R.string.group_panel_empty
                    else -> R.string.group_panel_start
                })
            }
            items(threads, key = { it.root.id }) { thread ->
                ThreadRow(thread, timestamp, enabled = !state.sending) {
                    state.openThread(thread.root)
                    onDismiss?.invoke()
                }
            }
            if (state.hasOlderThreads && error == null && !state.threadsLoading) item {
                TextButton({ load(true) }, Modifier.fillMaxWidth()) { Text(tr(R.string.group_panel_more)) }
            }
        }
    }
}

private fun ChatLine.sender() = if (mine) tr(R.string.chat_me) else author.ifBlank { tr(R.string.lite_member) }

private fun ChatLine.preview() = previewLine(text).ifBlank {
    if (imageIds.isNotEmpty()) tr(R.string.lite_attachment) else tr(R.string.chat_message)
}

@Composable
private fun ThreadRow(thread: ChatThread, clock: DateTimeFormatter, enabled: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val root = thread.root
    val title = remember(root) { root.title ?: root.preview() }
    val summary = remember(thread) {
        val last = thread.latestReply
        when {
            last != null -> tr(R.string.group_panel_line, last.sender(), last.preview())
            root.title != null -> {
                val text = previewLine(root.text.removePrefix(root.title).trimStart())
                if (text.isEmpty()) root.sender() else tr(R.string.group_panel_line, root.sender(), text)
            }
            else -> root.sender()
        }
    }
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = open)
        .heightIn(min = 54.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(summary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = colors.onSurfaceVariant)
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (thread.updatedAt > 0L) Text(remember(thread.updatedAt, clock) {
                clock.format(Instant.ofEpochMilli(thread.updatedAt))
            }, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                if (root.locked) Icon(Icons.Rounded.Lock, tr(R.string.group_panel_locked),
                    Modifier.size(13.dp), tint = colors.onSurfaceVariant)
                if (thread.replyCount > 0) Text(replyCount(thread.replyCount),
                    style = MaterialTheme.typography.labelMedium, color = colors.primary)
            }
        }
    }
}

internal fun replyCount(count: Int) = tr(R.string.group_panel_replies, count)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupThreadHeader(root: ChatLine, onBack: (() -> Unit)? = null, state: Conversations? = null) {
    var expanded by remember(root.id) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val title = remember(root) { root.title ?: root.preview() }
    val sender = root.sender()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.wb_back)) }
        Row(Modifier.weight(1f).clickable(role = Role.Button, onClickLabel = tr(R.string.group_panel_root)) {
            expanded = true
        }.heightIn(min = 48.dp).padding(start = if (onBack == null) 16.dp else 0.dp, end = 12.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(sender, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    if (root.locked) Icon(Icons.Rounded.Lock, tr(R.string.group_panel_locked),
                        Modifier.size(13.dp), tint = colors.onSurfaceVariant)
                    if (root.replyCount > 0) Text(replyCount(root.replyCount), color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        }
    }
    HorizontalDivider(color = colors.outlineVariant.copy(alpha = .55f))
    if (expanded) LiteModalBottomSheet(onDismissRequest = { expanded = false }, containerColor = colors.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(sender, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            IconButton({ expanded = false }) { Icon(Icons.Rounded.Close, tr(R.string.wb_close)) }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 18.dp)) {
            if (root.text.isNotBlank()) item {
                SelectionContainer { MarkdownBody(root.text, startsInCode = false, error = false) }
            }
            if (root.imageIds.isNotEmpty()) item {
                if (state != null) CloudMedia(root.imageIds, root.mediaLabels, state.ready, root.mine, state::preview)
                else Text(tr(R.string.lite_attachment))
            }
        }
    }
}

@Composable
private fun PanelNotice(message: Int) {
    Text(tr(message), Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
