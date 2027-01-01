package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.R
import dev.armyja.cindylite.im.ChatMember
import dev.armyja.cindylite.im.ChatLine
import dev.armyja.cindylite.im.ChatThread
import dev.armyja.cindylite.im.ChatThreadScope
import dev.armyja.cindylite.tasks.previewLine
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

@Composable
internal fun GroupMemberSuggestions(
    state: Conversations, query: String, onDismiss: () -> Unit, onChoose: (ChatMember) -> Unit
) {
    val group = state.target?.group ?: return
    val members = state.members
    val actors = state.actors
    val avatars = remember(actors) { actors.associate { it.id to it.avatar } }
    LifecycleStartEffect(state, group.id) {
        state.loadMembers()
        onStopOrDispose { }
    }
    MemberSuggestions(members, avatars, query, state.membersLoading, state.membersError, state.canMention,
        R.string.group_panel_no_members, { state.loadMembers() }, onDismiss, onChoose)
}

@Composable
internal fun MemberSuggestions(
    members: List<ChatMember>, avatars: Map<String, String?>, query: String, loading: Boolean, error: String?,
    enabled: Boolean, emptyLabel: Int, retry: () -> Unit, onDismiss: () -> Unit, onChoose: (ChatMember) -> Unit
) {
    val matches = remember(members, query) { filterGroupMentionCandidates(query, members) }
    val names = remember(members) { members.groupingBy { it.name.trim() }.eachCount() }
    val scroll = rememberLazyListState()
    LaunchedEffect(query) { scroll.scrollToItem(0) }
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth().padding(horizontal = 8.dp), shape = RoundedCornerShape(18.dp),
        color = colors.surfaceContainer, tonalElevation = 2.dp) {
        Row(Modifier.fillMaxWidth()) {
            LazyColumn(Modifier.weight(1f).heightIn(max = 164.dp), state = scroll) {
                if (error != null) item { Issue(error, retry) }
                if (matches.isEmpty() && error == null) item {
                    PanelNotice(when {
                        loading -> R.string.group_panel_loading
                        members.isEmpty() -> emptyLabel
                        else -> R.string.group_panel_no_matches
                    })
                }
                items(matches, key = { it.id }) { member ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button) {
                        onChoose(member)
                    }.heightIn(min = 48.dp).padding(start = 14.dp, end = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        BuddyAvatar(member.name, avatars[member.id], 30.dp)
                        Text(member.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyLarge)
                        val badge = when {
                            member.kind == "bot" -> R.string.lite_buddy
                            member.role == "owner" -> R.string.group_panel_owner
                            member.role == "admin" -> R.string.group_panel_admin
                            else -> null
                        }
                        if ((names[member.name.trim()] ?: 0) > 1) Text(member.id.takeLast(6),
                            color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                        else if (badge != null) Text(tr(badge), color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            IconButton(onDismiss) { Icon(Icons.Rounded.Close, tr(R.string.wb_close), Modifier.size(18.dp)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupThreads(state: Conversations, onNewTopic: () -> Unit, onDismiss: () -> Unit) {
    LiteModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        // Keep the search field stationary when an empty result replaces a long list.
        GroupThreadList(state, onNewTopic, Modifier.fillMaxHeight(.84f), onDismiss)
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
    val filter = state.threadScope
    val query = state.threadQuery
    val term = query.trim()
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
    fun filterBy(scope: ChatThreadScope, value: String) {
        if (!visible) return
        if (scope != filter || value.trim() != term) {
            retryOlder = false
            scroll.requestScrollToItem(0)
        }
        state.filterThreads(scope, value)
    }
    DisposableEffect(state, group.id) {
        onDispose { state.dismissThreads(group.id) }
    }
    LifecycleStartEffect(state, group.id) {
        visible = true
        state.threadsForeground(true, group.id)
        onStopOrDispose {
            visible = false
            state.threadsForeground(false, group.id)
        }
    }
    LaunchedEffect(state.threadsLoading, state.threadsError) {
        if (!state.threadsLoading && state.threadsError == null) retryOlder = false
    }
    // One automatic read per distinct tail. Repeated or filtered pages require an explicit tap.
    val tail = threads.lastOrNull()?.root?.id
    LaunchedEffect(group.id, filter, term, tail, visible, state.hasOlderThreads) {
        if (!visible || tail == null || !state.hasOlderThreads) return@LaunchedEffect
        snapshotFlow {
            !state.threadsLoading && state.threadsError == null && scroll.canScrollBackward &&
                (scroll.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1) >= (threads.size - 3).coerceAtLeast(0)
        }.first { it }
        load(true)
    }
    val loading = state.threadsLoading && threads.isEmpty()
    var slow by remember(filter, term, loading) { mutableStateOf(false) }
    LaunchedEffect(filter, term, loading) {
        if (loading) {
            delay(500)
            slow = true
        }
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
            if (onDismiss != null) IconButton(onDismiss) { Icon(Icons.Rounded.Close, tr(R.string.wb_close)) }
        }
        ThreadSearch(query) { filterBy(filter, it) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(filter == ChatThreadScope.MINE, { filterBy(ChatThreadScope.MINE, query) },
                label = { Text(tr(R.string.group_panel_related)) })
            FilterChip(filter == ChatThreadScope.ALL, { filterBy(ChatThreadScope.ALL, query) },
                label = { Text(tr(R.string.group_panel_all)) })
        }
        val error = state.threadsError
        if (error != null) Issue(error) {
            when {
                retryOlder && state.hasOlderThreads -> load(true)
                threads.isEmpty() -> load(false)
                else -> state.refreshThreads()
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = scroll,
            contentPadding = PaddingValues(bottom = 10.dp)) {
            if (threads.isEmpty() && error == null && (!loading || slow)) item {
                PanelNotice(when {
                    loading -> R.string.group_panel_loading
                    term.isNotEmpty() -> R.string.group_panel_no_results
                    filter == ChatThreadScope.MINE -> R.string.group_panel_none_related
                    group.topicMode -> R.string.group_panel_empty
                    else -> R.string.group_panel_start
                })
            }
            items(threads, key = { it.root.id }) { thread ->
                ThreadRow(thread, timestamp, term, enabled = !state.sending) {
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

@Composable
private fun ThreadSearch(query: String, change: (String) -> Unit) {
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium
    val hint = tr(R.string.group_panel_search)
    BasicTextField(query, change, Modifier.fillMaxWidth().padding(horizontal = 14.dp)
        .semantics { contentDescription = hint }, singleLine = true,
        textStyle = style.copy(color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() })) { field ->
        Row(Modifier.fillMaxWidth().background(colors.surfaceContainerHigh, CircleShape)
            .heightIn(min = 40.dp).padding(start = 13.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Search, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            Box(Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 5.dp)) {
                if (query.isEmpty()) Text(hint, style = style, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                field()
            }
            if (query.isNotEmpty()) IconButton({ change("") }, Modifier.size(38.dp)) {
                Icon(Icons.Rounded.Close, tr(R.string.group_panel_clear_search), Modifier.size(18.dp))
            }
        }
    }
}

private fun ChatLine.sender() = if (mine) tr(R.string.chat_me) else author.ifBlank { tr(R.string.lite_member) }

private fun ChatLine.preview() = previewLine(text).ifBlank {
    if (imageIds.isNotEmpty()) tr(R.string.lite_attachment) else tr(R.string.chat_message)
}

@Composable
private fun ThreadRow(thread: ChatThread, clock: DateTimeFormatter, query: String, enabled: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val root = thread.root
    val title = remember(root, query, colors.primary) {
        boardHighlight(boardExcerpt(root.title ?: root.preview(), query), query, colors.primary)
    }
    val summary = remember(thread, query, colors.primary) {
        val last = thread.latestReply
        val body = root.title?.let { previewLine(root.text.removePrefix(it).trimStart()) }.orEmpty()
        val preview = when {
            query.isNotEmpty() && root.author.contains(query, true) -> root.author
            query.isNotEmpty() && body.contains(query, true) -> tr(R.string.group_panel_line, root.sender(), body)
            last != null -> tr(R.string.group_panel_line, last.sender(), last.preview())
            body.isNotEmpty() -> tr(R.string.group_panel_line, root.sender(), body)
            else -> root.sender()
        }
        boardHighlight(boardExcerpt(preview, query), query, colors.primary)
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
    Row(Modifier.fillMaxWidth().padding(start = if (onBack != null) 6.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            IconButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.wb_back)) }
        }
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
                if (state != null) CloudMedia(root.imageIds, root.mediaLabels, state.ready, root.mine,
                    sizeOf = { root.pictureSizes[it] ?: state.previewSize(it) }, load = state::preview)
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
