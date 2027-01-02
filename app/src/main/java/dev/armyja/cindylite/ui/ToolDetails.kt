package dev.armyja.cindylite.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.tasks.ToolCall
import dev.armyja.cindylite.tasks.ToolKind
import dev.armyja.cindylite.tasks.label
import dev.armyja.cindylite.tasks.originalCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private fun toolKindIcon(kind: ToolKind): ImageVector = when (kind) {
    ToolKind.COMMAND -> Icons.Rounded.Terminal
    ToolKind.READ -> Icons.Rounded.Description
    ToolKind.EDIT -> Icons.Rounded.Edit
    ToolKind.DIRECTORY -> Icons.Rounded.FolderOpen
    ToolKind.SEARCH -> Icons.Rounded.Search
    ToolKind.WEB -> Icons.Rounded.Language
    ToolKind.PLAN -> Icons.Rounded.Checklist
    ToolKind.TEAM -> Icons.Rounded.Groups
    ToolKind.WAIT -> Icons.Rounded.Schedule
    ToolKind.PLUGIN -> Icons.Rounded.Extension
    ToolKind.OTHER -> Icons.Rounded.Build
}

@Composable
internal fun ToolEntry(call: ToolCall, active: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val failed = call.result?.failed == true
    val running = active && call.result == null
    val label = remember(
        call.name, call.input, call.inputPartial, call.toolSummary, LocalConfiguration.current.locales
    ) { call.label() }
    val tint = when {
        failed -> colors.error
        running -> colors.primary
        else -> colors.onSurfaceVariant
    }
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = tr(R.string.chat_tool_view), onClick = open)
        .heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(toolKindIcon(label.kind), null, Modifier.size(16.dp), tint = tint)
        Text(label.title(running), Modifier.weight(1f), fontSize = 13.sp, color = tint,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (failed) Text(tr(R.string.chat_failed), style = MaterialTheme.typography.labelSmall, color = tint)
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, tr(R.string.chat_tool_view), Modifier.size(17.dp), tint = tint)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToolDetailSheet(call: ToolCall, read: (suspend (ToolCall) -> ToolCall)?, connected: Boolean, close: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var attempt by remember { mutableIntStateOf(0) }
    var detail by remember(call) { mutableStateOf(call) }
    var reading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(call, attempt, connected) {
        failed = false
        reading = false
        if (read == null || !connected) return@LaunchedEffect
        if (call.inputPartial || call.input == null || call.result?.partial != false || call.result.text == null) {
            reading = true
            try {
                detail = read(call)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                failed = true
            } finally {
                reading = false
            }
        }
    }
    val output = detail.result
    val label = remember(
        detail.name, detail.input, detail.inputPartial, detail.toolSummary, LocalConfiguration.current.locales
    ) { detail.label() }
    val command = remember(detail.name, detail.input, detail.inputPartial) { detail.originalCommand() }
    var showFields by remember(call.rowId) { mutableStateOf(false) }
    val commandLines = formatted(command, pretty = false)
    val inputLines = if (command == null || showFields) formatted(detail.input) else emptyList()
    val outputLines = formatted(output?.text)
    LiteModalBottomSheet(onDismissRequest = close, containerColor = colors.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(toolKindIcon(label.kind), tr(R.string.chat_tool_details), tint = colors.primary)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(label.action, style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (detail.name.isNotBlank() && detail.name != label.action) {
                    Text(detail.name, style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (read != null && connected && !reading && (failed || output == null))
                IconButton({ attempt++ }) { Icon(Icons.Rounded.Refresh, tr(R.string.chat_tool_refresh)) }
            IconButton(close) { Icon(Icons.Rounded.Close, tr(R.string.chat_tool_close)) }
        }
        if (reading || failed) Text(if (failed) tr(R.string.chat_tool_error) else tr(R.string.chat_tool_loading),
            Modifier.padding(horizontal = 18.dp), style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant)
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp)) {
            if (command != null) section(tr(R.string.tool_original_command), command, commandLines, false, "")
            section(tr(R.string.chat_tool_input), detail.input, inputLines, detail.inputPartial, tr(R.string.chat_tool_no_input),
                expanded = command == null || showFields, toggle = if (command == null) null else ({ showFields = !showFields }))
            section(tr(R.string.chat_tool_result), output?.text, outputLines, output?.partial == true,
                if (output == null) tr(R.string.chat_tool_wait) else tr(R.string.chat_tool_empty), output?.failed == true)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
private fun LazyListScope.section(
    title: String, raw: String?, lines: List<String>, partial: Boolean, empty: String, failed: Boolean = false,
    expanded: Boolean = true, toggle: (() -> Unit)? = null
) {
    item {
        val colors = MaterialTheme.colorScheme
        val ctx = LocalContext.current
        val action = if (toggle == null) Modifier else Modifier.clickable(
            onClickLabel = tr(if (expanded) R.string.chat_collapse else R.string.chat_expand), onClick = toggle)
        Row(Modifier.fillMaxWidth().heightIn(min = 42.dp).then(action), verticalAlignment = Alignment.CenterVertically) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                if (toggle != null) Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                if (failed) Text(tr(R.string.chat_failed), color = colors.error, fontSize = 12.sp)
                if (partial) Text(tr(R.string.chat_tool_partial), color = colors.onSurfaceVariant, fontSize = 12.sp)
            }
            if (!raw.isNullOrEmpty()) IconButton({
                val ok = runCatching {
                    val clip = ClipData.newPlainText(title, raw)
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                    checkNotNull(ctx.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                }.isSuccess
                if (!ok || Build.VERSION.SDK_INT < 33) Toast.makeText(ctx,
                    if (ok) tr(R.string.chat_copied) else tr(R.string.chat_tool_copy_error), Toast.LENGTH_SHORT).show()
            }, Modifier.size(40.dp)) {
                Icon(Icons.Rounded.ContentCopy, tr(R.string.chat_tool_copy, title), Modifier.size(16.dp), tint = colors.onSurfaceVariant)
            }
        }
    }
    if (!expanded) return
    if (lines.isEmpty()) item {
        Text(empty, Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
    }
    items(lines.size) { index ->
        val top = if (index == 0) 12.dp else 0.dp
        val bottom = if (index == lines.lastIndex) 12.dp else 0.dp
        Text(lines[index], Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh,
            RoundedCornerShape(top, top, bottom, bottom)).padding(horizontal = 12.dp)
            .padding(top = top, bottom = bottom), fontFamily = FontFamily.Monospace, fontSize = 13.sp,
            lineHeight = 19.sp, color = MaterialTheme.colorScheme.onSurface)
    }
}

// Treat all output as untrusted plain text. Bound measurement even for a single huge line.
@Composable
private fun formatted(raw: String?, pretty: Boolean = true): List<String> = key(raw, pretty) {
    val lines by produceState(emptyList<String>()) {
        if (raw.isNullOrEmpty()) return@produceState
        value = withContext(Dispatchers.Default) {
            val json = raw.trim()
            val text = if (pretty && json.length <= 32768 && json.count { it == '[' || it == '{' } < 128) {
                try {
                    when {
                        json.startsWith('{') && json.endsWith('}') -> JSONObject(json).toString(2)
                        json.startsWith('[') && json.endsWith(']') -> JSONArray(json).toString(2)
                        else -> raw
                    }
                } catch (_: Exception) { raw }
            } else raw
            buildList {
                var start = 0
                while (start < text.length) {
                    var end = minOf(start + 1400, text.length)
                    if (end < text.length) {
                        val newline = text.lastIndexOf('\n', end)
                        if (newline > start + 500) end = newline
                        if (text[end].isLowSurrogate()) end--
                    }
                    add(text.substring(start, end))
                    start = if (text.getOrNull(end) == '\n') end + 1 else end
                }
            }
        }
    }
    lines
}
