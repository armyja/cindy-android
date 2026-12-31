package dev.armyja.cindylite.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.Task
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private class SendEntrance(val key: String) {
    val progress = Animatable(0f)
}

@Composable
fun ChatScreen(
    task: Task,
    messages: List<Message>,
    live: String,
    draft: String,
    connected: Boolean,
    sending: Boolean,
    loading: Boolean,
    hasOlder: Boolean,
    onDraft: (String) -> Unit,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOlder: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    deviceName: String = "",
    readOnly: Boolean = false,
    readOnlyHint: String = "伙伴会话 · 仅供查看",
    taskController: dev.armyja.cindylite.LiteModel? = null,
    taskTools: Boolean = taskController != null,
    group: dev.armyja.cindylite.Conversations? = null
) = key(task.id) {
    var confirmStop by remember(task.running, readOnly) { mutableStateOf(false) }
    val motion = LocalMotion.current
    var sends by remember { mutableIntStateOf(0) }
    // onSend appends the optimistic message synchronously. Only a local tap can
    // arm an entrance, so history refresh, recycling and confirmation never replay it.
    var entrance by remember(sends) {
        val outgoing = messages.lastOrNull()?.takeIf {
            motion && sends > 0 && it.role == "user" && it.id.startsWith("pending/")
        }
        mutableStateOf(outgoing?.let { SendEntrance(it.id + "/0") })
    }
    LaunchedEffect(entrance, motion) {
        val active = entrance ?: return@LaunchedEffect
        if (motion) active.progress.animateTo(1f, spring(
            dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 510f
        ))
        entrance = null
    }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        ChatHeader(task, deviceName, connected, loading, onBack, onRefresh)
        Timeline(
            messages, live, connected && task.running && !task.needsInput, loading, hasOlder, connected, onOlder,
            Modifier.weight(1f).fillMaxWidth(), if (motion) entrance else null, taskController
        )
        if (readOnly) {
            Text(
                readOnlyHint,
                Modifier.align(Alignment.CenterHorizontally).padding(vertical = 6.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
        } else {
            val submit = {
                onSend()
                if (motion) sends++
                Unit
            }
            if (taskTools) TaskComposer(taskController, task, draft, connected, sending, onDraft,
                submit, { confirmStop = true })
            else Composer(draft, connected, sending, task.running, onDraft, submit, group) { confirmStop = true }
        }
    }
    if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("停止当前任务？") },
            text = { Text("电脑将停止本轮执行。排队中的消息会保留并暂停发送。") },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = { confirmStop = false; onStop() }, enabled = connected) {
                    Text("停止执行", color = MaterialTheme.colorScheme.error)
                }
            }
        )
    }
}

@Composable
private fun ChatHeader(
    task: Task, deviceName: String, connected: Boolean, loading: Boolean,
    onBack: () -> Unit, onRefresh: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val engine = when (task.agent) {
        "claude-code", "cc" -> "Claude Code"
        "codex" -> "Codex"
        "pi" -> "Pi"
        else -> task.agent
    }
    val status = when {
        !connected -> "已断开"
        task.needsInput -> "待回复"
        task.running -> "运行中"
        task.completed -> "已完成"
        else -> "已连接"
    }
    val statusTint by animateColorAsState(
        when {
            !connected || task.needsInput -> colors.tertiary
            task.running -> colors.primary
            else -> colors.secondary
        }, animationSpec = if (LocalMotion.current) tween(180) else snap(), label = "连接状态"
    )
    var details by remember { mutableStateOf(false) }
    val model = listOf(task.model, engine).filter(String::isNotBlank).distinct().joinToString(" · ")
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回任务列表") }
        Column(Modifier.weight(1f).padding(vertical = 3.dp)) {
            Text(task.title, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(5.dp).background(statusTint, CircleShape))
                Text(status, fontSize = 11.sp, lineHeight = 16.sp, color = statusTint, maxLines = 1)
                if (model.isNotEmpty()) HeaderPill(model, Modifier.weight(1.15f, fill = false))
                if (deviceName.isNotBlank()) HeaderPill(deviceName, Modifier.weight(1f, fill = false), true)
            }
        }
        Box {
            IconButton(onClick = { details = true }) {
                Icon(Icons.Rounded.MoreVert, "对话详情和刷新", Modifier.size(21.dp))
            }
            DropdownMenu(expanded = details, onDismissRequest = { details = false }) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Text(task.title, style = MaterialTheme.typography.titleSmall)
                    if (model.isNotEmpty()) Text(model, style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant)
                    if (deviceName.isNotBlank()) Text(deviceName, style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant)
                }
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text(if (loading) "正在刷新…" else "刷新对话") },
                    leadingIcon = { Icon(Icons.Rounded.Refresh, null) },
                    enabled = connected && !loading,
                    onClick = { details = false; onRefresh() }
                )
            }
        }
    }
    if (loading && LocalMotion.current) LinearProgressIndicator(Modifier.fillMaxWidth().height(1.dp))
    else if (loading) HorizontalDivider(color = colors.primary)
    else HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
}

@Composable
private fun HeaderPill(value: String, modifier: Modifier, device: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(modifier.background(colors.surfaceContainerHigh, CircleShape)
        .padding(horizontal = 5.dp, vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
        if (device) {
            Icon(Icons.Rounded.Computer, null, Modifier.size(12.dp), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(3.dp))
        }
        Text(value, color = colors.onSurfaceVariant, fontSize = 11.sp, lineHeight = 15.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Timeline(
    messages: List<Message>, live: String, running: Boolean, loading: Boolean, hasOlder: Boolean,
    connected: Boolean, onOlder: () -> Unit, modifier: Modifier, entrance: SendEntrance?, controller: dev.armyja.cindylite.LiteModel?
) {
    val state = rememberLazyListState()
    val threshold = with(LocalDensity.current) { 64.dp.roundToPx() }
    val nearEnd by remember(state, threshold) {
        derivedStateOf { state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset <= threshold }
    }
    var follow by remember { mutableStateOf(true) }
    // The open end is item 0. Native layout keeps it pinned as a reply grows and the IME
    // changes the viewport. Stable keys hold the reader's place when older rows arrive.
    LaunchedEffect(state, threshold) {
        var wasScrolling = false
        snapshotFlow { state.isScrollInProgress to nearEnd }.collect { (scrolling, near) ->
            if (scrolling || wasScrolling) follow = near
            wasScrolling = scrolling
        }
    }
    var expanded by remember { mutableStateOf(emptySet<String>()) }
    val history = remember(messages, expanded) {
        historyParts(messages, expanded)
    }
    val anchorId = controller?.targetMessage
    LaunchedEffect(anchorId, messages, loading) {
        if (anchorId != null && !loading && controller.connected && !controller.verifyingLink) {
            val row = messages.firstOrNull { it.id == anchorId || it.clientId == anchorId }
            val index = history.indexOfFirst { it.key == row?.id?.plus("/0") }
            if (index >= 0) {
                follow = false
                state.scrollToItem(index)
            } else controller.notices.trySend("已打开任务，引用的消息不在当前加载范围内")
            controller.consumeTarget()
        }
    }
    val readingTools = remember(history, expanded) {
        expanded.isNotEmpty() && history.any { it.role == "tools" && it.key in expanded }
    }
    val chunks = remember { StreamChunks() }
    val displayText = remember(live) { hideCards(live) }
    val liveCopy = rememberUpdatedState(displayText)
    val stream = remember(displayText) { chunks.update(displayText) }
    val waiting = running && stream.isEmpty()
    LaunchedEffect(history.firstOrNull()?.key, stream.size, waiting) {
        if (follow && !readingTools && !state.isScrollInProgress) state.requestScrollToItem(0)
    }
    Box(modifier) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = state,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            reverseLayout = true,
            verticalArrangement = Arrangement.Top
        ) {
            if (waiting) item(key = "waiting") {
                Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (LocalMotion.current) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                    }
                    Text("正在执行…", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary)
                }
            }
            items(stream, key = { "live/" + it.key }, contentType = { "stream" }) {
                MessagePart(it, liveCopy)
            }
            items(history, key = { "history/" + it.key }, contentType = { it.role }) {
                if (it.role == "tools") {
                    val open = it.key in expanded
                    ToolSummary(it.text, open) {
                        expanded = if (open) expanded - it.key else expanded + it.key
                    }
                } else MessagePart(it, null, if (it.key == entrance?.key) entrance else null)
            }
            if (hasOlder) item(key = "older") {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    TextButton(onClick = onOlder, enabled = connected && !loading) {
                        Text("加载更早消息")
                    }
                }
            }
        }
        if (!running && history.isEmpty() && stream.isEmpty() && !loading && !hasOlder) {
            Text("还没有消息", Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!nearEnd) {
            SmallFloatingActionButton(
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shape = CircleShape,
                onClick = {
                    expanded = emptySet()
                    follow = true
                    state.requestScrollToItem(0)
                }
            ) {
                Icon(Icons.Rounded.ArrowDownward, "回到最新消息", Modifier.size(20.dp))
            }
        }
    }
}

private data class Part(
    val key: String, val role: String, val createdAt: Long,
    val text: String, val fullText: String, val first: Boolean, val last: Boolean,
    val startsInCode: Boolean, val offset: Int, val author: String? = null
)

private fun Message.isTool() = role == "system" && text.startsWith("使用工具 · ") && '\n' !in text

private fun historyParts(messages: List<Message>, expanded: Set<String>): List<Part> = buildList<Part> {
    var next = 0
    while (next < messages.size) {
        val start = next
        val row = messages[next++]
        if (row.isTool()) {
            while (next < messages.size && messages[next].isTool()) next++
        }
        val count = next - start
        if (count == 1) {
            addParts(row)
        } else {
            val key = "tools/${row.id}"
            // Keep the summary anchored at the bottom when the list expands upward.
            if (key in expanded) for (i in start until next) addParts(messages[i])
            add(Part(key, "tools", 0, "$count 次工具调用", "", true, true, false, 0))
        }
    }
}.asReversed()

@Composable
private fun ToolSummary(label: String, open: Boolean, toggle: () -> Unit) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val angle by animateFloatAsState(if (open) 90f else 0f,
        if (LocalMotion.current) tween(140) else snap(), label = "工具记录")
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = if (open) "收起工具记录" else "展开工具记录",
        onClick = toggle).heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.Terminal, null, Modifier.size(16.dp), tint = color)
        Spacer(Modifier.width(8.dp))
        Text(label, color = color, fontSize = 13.sp)
        Spacer(Modifier.width(4.dp))
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null,
            Modifier.size(17.dp).graphicsLayer { rotationZ = angle }, tint = color)
    }
}

// The finished parts are immutable. On append, only split the open tail again.
// A correction, a hidden card, or a truncated window can replace the prefix.
private class StreamChunks {
    private var source = ""
    private var parts = emptyList<Part>()

    fun update(text: String): List<Part> {
        val tail = parts.lastOrNull()?.takeIf { text.startsWith(source) }
        parts = buildList {
            if (tail != null) addAll(parts.subList(0, parts.lastIndex))
            if (text.isNotEmpty()) {
                splitMessage(Message("stream", "assistant", text, 0), text,
                    maxChars = 768, resume = tail, streaming = true)
            }
        }
        source = text
        return parts.asReversed()
    }
}

private fun MutableList<Part>.addParts(message: Message) {
    if (message.role !in visibleRoles) return
    val text = if (message.role == "assistant") hideCards(message.text) else message.text
    splitMessage(message, text, maxChars = 1536)
}

private fun MutableList<Part>.splitMessage(
    message: Message, text: String, maxChars: Int, resume: Part? = null, streaming: Boolean = false
) {
    var start = resume?.offset ?: 0
    if (start == 0 && text.isBlank()) return
    var index = if (resume == null) 0 else size
    var insideCode = resume?.startsInCode ?: false
    while (start < text.length) {
        var end = minOf(start + maxChars, text.length)
        if (end < text.length) {
            val lineEnd = (end downTo start + maxChars / 2).firstOrNull { text[it] == '\n' }
            if (lineEnd != null) end = lineEnd
            else {
                val wordEnd = (end downTo end - 64).firstOrNull { text[it - 1] == ' ' }
                if (wordEnd != null) end = wordEnd
                if (text[end].isLowSurrogate()) end--
            }
        }
        if (!insideCode && message.role == "assistant" && end < text.length) {
            val boundary = tableBoundary(text, start, end)
            if (boundary > start) end = boundary
        }
        val next = if (end < text.length && text[end] == '\n') end + 1 else end
        val fragment = text.substring(start, end)
        add(Part(message.id + "/" + index++, message.role, message.createdAt,
            fragment, if (!streaming) text else "",
            start == 0, next == text.length, insideCode, start, message.author))
        if (next < text.length && fragment.contains(fence)) {
            for (line in fragment.lineSequence()) if (line.isFence()) insideCode = !insideCode
        }
        start = next
    }
}

private val visibleRoles = setOf("user", "assistant", "system", "error")
private const val fence = "```"
private const val cardOpener = fence + "cindy-ui"
private val cardEnd = Regex("""(?m)^[ \t]*```[ \t]*\r?$""")

private fun String.isFence(): Boolean = trimStart().startsWith(fence)

private fun hideCards(text: String): String {
    var start = text.indexOf(cardOpener)
    if (start < 0) return text
    return buildString {
        var cursor = 0
        while (start >= 0) {
            append(text, cursor, start)
            append("［请在官方客户端查看互动内容］")
            // A JSON string in the card may itself contain Markdown backticks.
            val end = cardEnd.find(text, start + cardOpener.length) ?: return@buildString
            cursor = end.range.last + 1
            start = text.indexOf(cardOpener, cursor)
        }
        append(text, cursor, text.length)
    }
}

private val timeFormat = DateTimeFormatter.ofPattern("HH:mm")

@Composable
private fun MessagePart(part: Part, liveCopy: State<String>?, entrance: SendEntrance? = null) {
    val colors = MaterialTheme.colorScheme
    val user = part.role == "user"
    val error = part.role == "error"
    if (part.role == "system") {
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Terminal, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            Text(part.text, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        return
    }

    val label = when {
        user -> "我"
        error -> "执行出错"
        liveCopy != null -> "Cindy · 正在回复"
        else -> part.author ?: "Cindy"
    }
    val context = LocalContext.current
    var anchor by remember(part.key) { mutableStateOf<IntOffset?>(null) }
    val copy = {
        val result = runCatching {
            val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
            clipboard.setPrimaryClip(ClipData.newPlainText("消息", liveCopy?.value ?: part.fullText))
        }
        if (result.isFailure || Build.VERSION.SDK_INT < 33) {
            Toast.makeText(context, if (result.isSuccess) "已复制" else "无法复制消息", Toast.LENGTH_SHORT).show()
        }
    }
    Column(
        Modifier.fillMaxWidth().padding(bottom = if (part.last) 5.dp else 0.dp)
            .semantics { onLongClick("复制消息") { copy(); true } }
            .pointerInput(part.key) {
                detectTapGestures(onLongPress = { anchor = IntOffset(it.x.toInt(), it.y.toInt()) })
            },
        horizontalAlignment = if (user) Alignment.End else Alignment.Start
    ) {
        // Anchor beside the pressed text, even if this segment extends beyond the viewport.
        anchor?.let { point ->
            Box(Modifier.align(Alignment.Start).absoluteOffset { point }) {
                DropdownMenu(expanded = true, onDismissRequest = { anchor = null }) {
                    DropdownMenuItem(
                        text = { Text("复制消息") },
                        leadingIcon = { Icon(Icons.Rounded.ContentCopy, null, Modifier.size(18.dp)) },
                        onClick = { anchor = null; copy() }
                    )
                }
            }
        }
        if (part.first) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp,
                    color = when {
                        error -> colors.error
                        user -> colors.onSurfaceVariant
                        else -> colors.primary
                    })
                if (part.createdAt > 0) {
                    val stamp = remember(part.createdAt) {
                        Instant.ofEpochMilli(part.createdAt).atZone(ZoneId.systemDefault()).format(timeFormat)
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(stamp, fontSize = 11.sp, lineHeight = 16.sp, fontFamily = FontFamily.Monospace,
                        color = colors.onSurfaceVariant)
                }
            }
        }
        val bodyStyle = MaterialTheme.typography.bodyLarge.copy(
            fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp
        )
        if (user) {
            val top = if (part.first) 13.dp else 0.dp
            val bottom = if (part.last) 13.dp else 0.dp
            val glide = if (part.first && entrance != null) Modifier.graphicsLayer {
                val remaining = 1f - entrance.progress.value
                transformOrigin = TransformOrigin(1f, 1f)
                translationY = 10.dp.toPx() * remaining
                scaleX = 1f - 0.03f * remaining
                scaleY = scaleX
            } else Modifier
            Box(Modifier.fillMaxWidth(0.9f), contentAlignment = Alignment.CenterEnd) {
                Text(
                    userBody(part.text, part.startsInCode),
                    Modifier.then(if (part.first && part.last) Modifier else Modifier.fillMaxWidth())
                        .then(glide)
                        .background(colors.surfaceContainerHigh, RoundedCornerShape(top, top, bottom, bottom))
                        .padding(horizontal = 10.dp)
                        .padding(top = if (part.first) 5.dp else 0.dp, bottom = if (part.last) 5.dp else 0.dp),
                    style = bodyStyle,
                    color = colors.onSurface
                )
            }
        } else {
            MarkdownBody(part.text, part.startsInCode, error)
        }
    }
}

@Composable
private fun Composer(
    draft: String, connected: Boolean, sending: Boolean, running: Boolean,
    onDraft: (String) -> Unit, onSend: () -> Unit, group: dev.armyja.cindylite.Conversations?, onStop: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val motion = LocalMotion.current
    val canSend = connected && (draft.isNotBlank() || group?.image != null) && !sending
    if (group != null) GroupPreview(group)
    val border by animateColorAsState(
        if (focused) colors.primary.copy(alpha = 0.72f) else colors.outlineVariant,
        if (motion) tween(160) else snap(), label = "输入框边框"
    )
    val scale by animateFloatAsState(if (canSend || sending) 1f else 0.92f,
        if (motion) tween(150) else snap(), label = "发送按钮")
    val inputStyle = MaterialTheme.typography.bodyLarge.copy(
        fontSize = 15.sp, lineHeight = 22.sp, letterSpacing = 0.sp, color = colors.onSurface
    )
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        color = colors.surfaceContainerHigh,
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(1.dp, border)
    ) {
        Row(Modifier.padding(start = 14.dp, end = 1.dp),
            verticalAlignment = Alignment.Bottom) {
            if (group != null) GroupMediaPicker(group)
            BasicTextField(
                value = draft,
                onValueChange = onDraft,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).onFocusChanged { focused = it.isFocused },
                maxLines = 5,
                textStyle = inputStyle,
                cursorBrush = SolidColor(colors.primary),
                decorationBox = { input ->
                    Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
                        if (draft.isEmpty()) {
                            Text(if (running) "追加消息…" else "继续对话…",
                                style = inputStyle, color = colors.onSurfaceVariant)
                        }
                        input()
                    }
                }
            )
            if (running) {
                IconButton(onClick = onStop, enabled = connected && !sending) {
                    Icon(Icons.Rounded.Stop, "停止执行", tint = colors.error)
                }
            }
            FilledIconButton(onClick = onSend, enabled = canSend,
                modifier = Modifier.graphicsLayer { scaleX = scale; scaleY = scale },
                colors = IconButtonDefaults.filledIconButtonColors(
                    disabledContainerColor = colors.onSurface.copy(alpha = 0.1f),
                    disabledContentColor = colors.onSurfaceVariant
                )) {
                if (sending && motion) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else if (sending) Icon(Icons.Rounded.MoreHoriz, "正在发送")
                else Icon(Icons.Rounded.ArrowUpward, "发送消息")
            }
        }
    }
}
