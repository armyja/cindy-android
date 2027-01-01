package dev.armyja.cindylite.ui

import android.text.format.Formatter
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.ComputerDirectory
import dev.armyja.cindylite.tasks.ComputerFile
import dev.armyja.cindylite.tasks.ComputerFileKind
import dev.armyja.cindylite.tasks.ComputerFilesIssue
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Modal-only history. Never put paths or directory listings in saved instance state.
private class FolderVisit(val path: String) {
    var cached: ComputerDirectory? = null
    var index = 0
    var offset = 0
}

@Composable
internal fun ComputerFolder(
    deviceName: String,
    initialPath: String,
    listDirectory: suspend (String) -> ComputerDirectory,
    onDismiss: () -> Unit
) {
    val history = remember(deviceName, initialPath) { mutableStateListOf(FolderVisit(initialPath)) }
    val visit = history.last()
    val back: () -> Unit = {
        if (history.size > 1) history.removeAt(history.lastIndex) else onDismiss()
    }
    LiteDialog(onDismissRequest = back,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val colors = MaterialTheme.colorScheme
        Surface(Modifier.safeDrawingPadding().padding(10.dp).sizeIn(maxWidth = 680.dp, maxHeight = 720.dp)
            .fillMaxSize(), shape = RoundedCornerShape(22.dp), color = colors.surface) {
            key(visit) {
                val scroll = remember { LazyListState(visit.index, visit.offset) }
                var directory by remember { mutableStateOf(visit.cached) }
                var error by remember { mutableStateOf<String?>(null) }
                var attempt by remember { mutableIntStateOf(0) }
                var loading by remember { mutableStateOf(directory == null) }
                LaunchedEffect(attempt) {
                    if (attempt == 0 && directory != null) return@LaunchedEffect
                    error = null
                    loading = true
                    try {
                        val result = listDirectory(visit.path)
                        currentCoroutineContext().ensureActive()
                        directory = result
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        directory = null
                        error = (e as? ComputerFilesIssue)?.message ?: tr(R.string.computer_folder_error)
                    } finally {
                        loading = false
                    }
                }

                val data = directory
                Column {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (history.size > 1) IconButton(back) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.wb_back))
                        } else Icon(Icons.Rounded.Computer, null, Modifier.padding(13.dp).size(22.dp),
                            tint = colors.onSurfaceVariant)
                        Text(deviceName.ifBlank { tr(R.string.computer_folder_device) },
                            Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (data != null) IconButton({ attempt++ }, enabled = !loading) {
                            Icon(Icons.Rounded.Refresh, tr(R.string.wb_refresh), Modifier.size(21.dp))
                        }
                        IconButton(onDismiss) { Icon(Icons.Rounded.Close, tr(R.string.wb_close)) }
                    }
                    // Keep the leaf visible first, while allowing inspection of the entire path.
                    val path = data?.path ?: visit.path
                    val pathScroll = remember(path) { ScrollState(Int.MAX_VALUE) }
                    Text(path, Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 10.dp)
                        .horizontalScroll(pathScroll), style = MaterialTheme.typography.bodySmall,
                        maxLines = 1, softWrap = false, color = colors.onSurfaceVariant)
                    HorizontalDivider(color = colors.outlineVariant)
                    if (data == null || data.entries.isEmpty() && !data.truncated) {
                        val message = error ?: tr(if (data == null) R.string.computer_folder_loading
                            else R.string.computer_folder_empty)
                        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(message, style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center, color = colors.onSurfaceVariant)
                                if (error != null) TextButton({ attempt++ }) { Text(tr(R.string.wb_retry)) }
                            }
                        }
                    } else {
                        FolderEntries(data, scroll) { child ->
                            if (history.last() !== visit) return@FolderEntries
                            visit.cached = data
                            visit.index = scroll.firstVisibleItemIndex
                            visit.offset = scroll.firstVisibleItemScrollOffset
                            history.add(FolderVisit(child))
                            // Bound cached listings while retaining scroll positions deeper in the tree.
                            history.getOrNull(history.lastIndex - 3)?.cached = null
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FolderEntries(directory: ComputerDirectory, scroll: LazyListState, enter: (String) -> Unit) {
    val language = uiLanguageTag()
    val clock = remember(language) {
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.forLanguageTag(language))
            .withZone(ZoneId.systemDefault())
    }
    LazyColumn(Modifier.fillMaxSize(), state = scroll, contentPadding = PaddingValues(vertical = 4.dp)) {
        if (directory.truncated) item {
            Text(tr(R.string.computer_folder_partial), Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
        }
        items(directory.entries, contentType = { it.kind }) { file ->
            FolderEntry(file, clock, enter)
        }
    }
}

@Composable
private fun FolderEntry(file: ComputerFile, clock: DateTimeFormatter, enter: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val folder = file.kind == ComputerFileKind.DIRECTORY
    val link = file.kind == ComputerFileKind.SYMLINK
    val context = LocalContext.current
    val details = remember(file, clock, context) {
        buildList {
            if (link) add(tr(R.string.computer_folder_symlink))
            if (file.kind == ComputerFileKind.FILE) file.size?.let { add(Formatter.formatShortFileSize(context, it)) }
            file.mtimeMs?.let { add(clock.format(Instant.ofEpochMilli(it))) }
        }.joinToString("  ·  ")
    }
    val action = if (folder) Modifier.clickable(role = Role.Button,
        onClickLabel = tr(R.string.computer_folder_open)) { enter(file.path) } else Modifier
    Row(Modifier.fillMaxWidth().then(action).heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(when {
            folder -> Icons.Rounded.Folder
            link -> Icons.Rounded.Link
            else -> Icons.AutoMirrored.Rounded.InsertDriveFile
        }, null, Modifier.size(22.dp), tint = if (folder) colors.primary else colors.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(file.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (details.isNotEmpty()) Text(details, style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant)
        }
        if (folder) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null,
            Modifier.size(18.dp), tint = colors.onSurfaceVariant)
    }
}
