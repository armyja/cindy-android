package dev.armyja.cindylite.ui

import android.app.Activity
import android.content.Intent
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.R
import dev.armyja.cindylite.im.CHAT_FILE_STUB
import dev.armyja.cindylite.im.CHAT_MARKDOWN
import dev.armyja.cindylite.im.isChatMarkdown
import dev.armyja.cindylite.tasks.TaskAttachment
import dev.armyja.cindylite.tasks.PictureSize
import dev.armyja.cindylite.tr
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun GroupMediaPicker(group: Conversations) {
    val room = group.target ?: return
    val thread = group.thread?.id
    key(room.key, thread) {
        val enabled = !group.sending && group.ready && group.editing == null && !group.readOnly
        ComposerMediaPicker(TaskAttachment.MAX_BYTES, enabled) { file ->
            group.selectAttachment(room.key, thread, file)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComposerMediaPicker(remaining: Int, enabled: Boolean, picked: (TaskAttachment) -> Unit) =
    ComposerAttachmentsPicker(remaining, 1, enabled) { it.firstOrNull()?.let(picked) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComposerAttachmentsPicker(
    remainingBytes: Int,
    remainingCount: Int,
    enabled: Boolean,
    scopeKey: Any? = null,
    picked: (List<TaskAttachment>) -> Unit
) {
    val context = LocalContext.current
    val report: (String) -> Unit = { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    val picker = rememberAttachmentsPicker(remainingBytes, remainingCount, picked, report, allowVideo = true, scopeKey = scopeKey)
    val camera = rememberTaskCamera(remainingBytes, { picked(listOf(it)) }, report)
    var menu by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) menu = false }
    IconButton(onClick = { menu = true }, enabled = enabled) {
        Icon(Icons.Rounded.Add, tr(R.string.chat_more_actions), Modifier.size(24.dp))
    }
    if (menu) LiteModalBottomSheet(onDismissRequest = { menu = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Text(tr(R.string.chat_add), Modifier.padding(horizontal = 20.dp),
            style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(2.dp))
        AttachmentCommands(picker, camera) { menu = false }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
internal fun GroupPreview(group: Conversations) {
    val file = group.image ?: return
    val remove: (() -> Unit)? = if (group.sending) null else ({ group.image = null })
    Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)) {
        if (file.isImagePreview()) AttachmentPreview(file, remove)
        else InputChip(selected = true, onClick = { remove?.invoke() }, enabled = remove != null,
            label = { Text(file.name, Modifier.widthIn(max = 190.dp), maxLines = 1,
                overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.InsertDriveFile, null, Modifier.size(16.dp)) },
            trailingIcon = { Icon(Icons.Rounded.Close, tr(R.string.chat_remove_attachment), Modifier.size(16.dp)) })
    }
}

/** Prefer trusted cached/metadata size, then loader callback/file bounds, then decoded size. */
internal fun resolveMediaSize(
    trusted: PictureSize?,
    reported: PictureSize?,
    decoded: PictureSize?
): PictureSize? = trusted ?: reported ?: decoded

internal fun acceptMediaSize(active: Boolean, current: PictureSize?): Boolean =
    active && current == null

/** Keep image/file messages visible with a compact 4:3 placeholder while metadata is being read. */
internal fun mediaFrame(hint: PictureSize?, limit: Dp, maxHeight: Dp, multiple: Boolean, taskGallery: Boolean): PictureFrame {
    if (hint != null) return pictureFrame(hint, limit, maxHeight)
    val height = when {
        multiple -> maxHeight
        taskGallery -> minOf(188.dp, limit * .625f)
        else -> minOf(152.dp, limit * .6f)
    }
    return PictureFrame(minOf(limit, height * (4f / 3f)).coerceAtLeast(1.dp), height.coerceAtLeast(1.dp))
}

@Composable
internal fun CloudMedia(
    ids: List<String>, labels: Map<String, String>, ready: Boolean, mine: Boolean,
    taskGallery: Boolean = false, sizeOf: (String) -> PictureSize? = { null },
    cached: (String) -> TaskAttachment? = { null },
    load: suspend (String, Boolean, (PictureSize) -> Unit) -> TaskAttachment?
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val uniqueIds = remember(ids) { ids.distinct() }
    val multiple = uniqueIds.size > 1
    val maxHeight = when {
        taskGallery -> if (multiple) 156.dp else 250.dp
        else -> if (multiple) 118.dp else 202.dp
    }
    val latest by rememberUpdatedState(load)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val limit = minOf(maxWidth, if (taskGallery) 338.dp else 278.dp)
        // A task gallery owns a whole list item. Embedded media separates the
        // author and the caption inside a bubble or a topic preview.
        LazyRow(Modifier.fillMaxWidth().then(if (taskGallery) Modifier else messageEdges),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, if (mine) Alignment.End else Alignment.Start)) {
            items(uniqueIds, key = { it }) { id ->
                var retry by remember { mutableIntStateOf(0) }
                val initialHint = sizeOf(id)
                var file by remember(id, retry) { mutableStateOf(cached(id)) }
                // Preserve learned bounds for the same id across retries so it never snaps back to a placeholder.
                var reportedSize by remember(id) { mutableStateOf<PictureSize?>(null) }
                var decodedSize by remember(id) { mutableStateOf<PictureSize?>(null) }
                var done by remember(id, ready, retry) { mutableStateOf(false) }
                var failure by remember(id, ready, retry) { mutableStateOf<String?>(null) }
                val resolvedSize = resolveMediaSize(initialHint, reportedSize ?: file?.pictureSize, decodedSize)
                val frame = mediaFrame(resolvedSize, limit, maxHeight, multiple, taskGallery)
                LaunchedEffect(id, ready, retry, lifecycle) {
                    if (ready) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        if (done || file != null) return@repeatOnLifecycle
                        val blockJob = coroutineContext.job
                        try {
                            val loaded = latest(id, true) { size ->
                                if (acceptMediaSize(blockJob.isActive, reportedSize)) reportedSize = size
                            }?.takeIf {
                                it.isImagePreview() || it.mime == CHAT_MARKDOWN || it.mime == CHAT_FILE_STUB
                            }
                            blockJob.ensureActive()
                            file = loaded
                            loaded?.pictureSize?.let {
                                if (acceptMediaSize(blockJob.isActive, reportedSize)) reportedSize = it
                            }
                        } catch (error: IOException) {
                            blockJob.ensureActive()
                            failure = error.message
                        }
                        blockJob.ensureActive()
                        done = true
                    }
                }
                val item = file
                val colors = MaterialTheme.colorScheme
                when {
                    item?.mime == CHAT_MARKDOWN -> CloudMarkdown(item) { latest(id, false) {} }
                    item?.mime == CHAT_FILE_STUB -> CloudFileCard(item.name, ready,
                        load = { latest(id, false) {} })
                    item != null -> AttachmentPreview(
                        item,
                        frame = frame,
                        original = { latest(id, false) {} },
                        onSize = { size -> if (decodedSize == null) decodedSize = size }
                    )
                    !done && isChatMarkdown(labels[id].orEmpty(), null) ->
                        MarkdownFileRow(labels[id].orEmpty(), null)
                    else -> {
                        val canRetry = done && failure != tr(R.string.lite_image_unsupported) &&
                            failure != tr(R.string.lite_image_size) &&
                            failure != tr(R.string.chat_markdown_large) &&
                            failure != tr(R.string.chat_file_too_large)
                        Surface(onClick = { retry++ }, enabled = canRetry, shape = RoundedCornerShape(13.dp),
                            color = if (done) colors.surfaceContainerHigh else colors.surfaceContainerLow,
                            modifier = Modifier.size(frame.width, frame.height)) {
                            Column(Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(if (done) Icons.AutoMirrored.Rounded.InsertDriveFile else Icons.Rounded.Image, null,
                                    tint = colors.onSurfaceVariant)
                                if (done) {
                                    Text(labels[id] ?: tr(if (taskGallery) R.string.lite_image else R.string.lite_file),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodySmall)
                                    failure?.let {
                                        Text(it, style = MaterialTheme.typography.labelSmall, maxLines = 2,
                                            overflow = TextOverflow.Ellipsis)
                                    }
                                    if (canRetry) Text(tr(R.string.wb_retry),
                                        style = MaterialTheme.typography.labelMedium, color = colors.primary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun validChatSaveUri(value: String): Boolean {
    if (!value.startsWith("content://")) return false
    if (value.any { it.isISOControl() || it.category == CharCategory.FORMAT ||
            it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) return false
    val rest = value.removePrefix("content://")
    val authority = rest.substringBefore('/')
    return authority.isNotBlank() && '/' in rest
}

internal fun safeChatFile(file: TaskAttachment): Boolean {
    if (file.bytes.size !in 1..TaskAttachment.MAX_BYTES) return false
    val name = file.name
    if (name.isBlank() || name == "." || name == ".." || '/' in name || '\\' in name || ':' in name ||
        name.toByteArray().size > TaskAttachment.MAX_NAME_BYTES) return false
    if (name.any { it.isISOControl() || it.category == CharCategory.FORMAT ||
            it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) return false
    return file.mime.length <= 512 && file.mime.none { it.isISOControl() }
}

/** Non-image media show their real name. The original is fetched only after the system picker
 * returns a content:// destination, which also re-checks that the same conversation is visible. */
@Composable
private fun CloudFileCard(name: String, enabled: Boolean, load: suspend () -> TaskAttachment?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null ||
            !validChatSaveUri(uri.toString()) || uri.scheme != "content" || uri.authority.isNullOrBlank()) {
            busy = false
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            try {
                val file = load() ?: throw IOException()
                if (!safeChatFile(file)) throw IOException()
                if (!validChatSaveUri(uri.toString()) || uri.scheme != "content" || uri.authority.isNullOrBlank())
                    throw IOException()
                withContext(Dispatchers.IO) {
                    if (uri.scheme != "content" || uri.authority.isNullOrBlank()) throw IOException()
                    context.contentResolver.openOutputStream(uri, "w")?.use { it.write(file.bytes) }
                        ?: throw IOException()
                }
                Toast.makeText(context, tr(R.string.delivery_saved), Toast.LENGTH_SHORT).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(context, tr(R.string.delivery_failed), Toast.LENGTH_SHORT).show()
            } finally {
                busy = false
            }
        }
    }
    fun save() {
        if (busy || !enabled) return
        if (name.isBlank() || name == "." || name == ".." || '/' in name || '\\' in name || ':' in name ||
            name.toByteArray().size > TaskAttachment.MAX_NAME_BYTES ||
            name.any { it.isISOControl() || it.category == CharCategory.FORMAT ||
                it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) {
            failure = tr(R.string.delivery_failed)
            return
        }
        busy = true
        failure = null
        val extension = name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: "application/octet-stream"
        try {
            saver.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = mime
                putExtra(Intent.EXTRA_TITLE, name)
            })
        } catch (_: RuntimeException) {
            failure = tr(R.string.delivery_failed)
            busy = false
        }
    }
    Column(Modifier.widthIn(max = 250.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Surface(onClick = ::save, enabled = enabled && !busy, shape = RoundedCornerShape(14.dp),
            color = colors.surfaceContainerHigh) {
            Row(Modifier.padding(start = 11.dp, end = 12.dp, top = 9.dp, bottom = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Icon(Icons.AutoMirrored.Rounded.InsertDriveFile, null, Modifier.size(21.dp),
                    tint = colors.primary)
                Column(Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 2,
                        overflow = TextOverflow.MiddleEllipsis)
                    Text(tr(R.string.chat_file_save_hint), style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        failure?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, color = colors.error,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
