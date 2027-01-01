package dev.armyja.cindylite.ui

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.armyja.cindylite.R
import dev.armyja.cindylite.im.isChatMarkdown
import dev.armyja.cindylite.im.markdownText
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.TaskAttachment
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

@Composable
internal fun MarkdownFileRow(name: String, open: (() -> Unit)?) {
    Surface(onClick = { open?.invoke() }, enabled = open != null, shape = RoundedCornerShape(13.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.widthIn(max = 256.dp).heightIn(min = 48.dp).padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Description, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Text(name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium)
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, tr(R.string.chat_markdown_open), Modifier.size(18.dp))
        }
    }
}

@Composable
internal fun CloudMarkdown(file: TaskAttachment, original: suspend () -> TaskAttachment?) {
    var open by remember(file) { mutableStateOf(false) }
    MarkdownFileRow(file.name) { open = true }
    if (!open) return
    val dismiss = { open = false }
    val load by rememberUpdatedState(original)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var attempt by remember { mutableIntStateOf(0) }
    var parts by remember { mutableStateOf<List<Part>?>(null) }
    var failed by remember(attempt) { mutableStateOf(false) }
    LaunchedEffect(file, lifecycle, attempt) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (parts != null || failed) return@repeatOnLifecycle
            parts = try {
                val source = load()
                withContext(Dispatchers.Default) { source?.documentParts(file.name) }
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                null
            }
            failed = parts == null
        }
    }
    LiteDialog(dismiss, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(dismiss) { Icon(Icons.Rounded.Close, tr(R.string.wb_close_preview)) }
                    Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                }
                val body = parts
                if (body != null) DocumentBody(body)
                else Column(Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center) {
                    Text(tr(if (failed) R.string.chat_markdown_unreadable else R.string.chat_markdown_loading),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (failed) TextButton({ attempt++ }) { Text(tr(R.string.chat_retry)) }
                }
            }
        }
    }
}

/** Split text directly: an attached document can describe a Cindy card but can never instantiate it. */
internal fun TaskAttachment.documentParts(expectedName: String): List<Part>? {
    if (name != expectedName || !isChatMarkdown(name, mime)) return null
    val body = markdownText() ?: return null
    return buildList<Part> {
        splitMessage(Message("document", "assistant", body, 0), body, maxChars = 1536)
    }
}

@Composable
internal fun DocumentBody(parts: List<Part>, plain: Boolean = false) {
    val context = LocalContext.current
    val blocked = remember(context) {
        object : UriHandler {
            override fun openUri(uri: String) {
                Toast.makeText(context, tr(R.string.chat_markdown_links), Toast.LENGTH_SHORT).show()
            }
        }
    }
    var selection by remember(parts) { mutableStateOf<MessageSelection?>(null) }
    selection?.let { FullMessageSelection(it) { selection = null } }
    // No task/device navigation or external intents from untrusted file contents.
    // Render table cells as text even inside the independent full-screen table dialog.
    CompositionLocalProvider(LocalUriHandler provides blocked, LocalOpenFolder provides null,
        LocalTaskJump provides { blocked.openUri("") }, LocalCardPlainText provides true) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp)) {
            items(parts, key = { it.key }) { part ->
                val snapshot = remember(part) { MessageSelection(part.fullText, null, "", part.first && part.last) }
                SelectableMessage(null, { snapshot }, { value, _ -> selection = value }) {
                    if (plain) Text(part.text, style = MaterialTheme.typography.bodySmall,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                    else MarkdownBody(part.text, part.startsInCode, error = false)
                }
            }
        }
    }
}
