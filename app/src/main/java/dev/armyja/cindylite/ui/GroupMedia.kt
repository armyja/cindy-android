package dev.armyja.cindylite.ui

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.tasks.TaskAttachment

@Composable
internal fun GroupMediaPicker(group: Conversations) {
    val context = LocalContext.current
    val picker = rememberAttachmentPicker(TaskAttachment.MAX_BYTES, { file ->
        if (!group.sending) group.image = file
    }, { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() })
    IconButton(onClick = { picker(true) }, enabled = !group.sending && group.ready) {
        Icon(Icons.Rounded.Image, tr(R.string.wb_pick_image), tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
internal fun GroupPreview(group: Conversations) {
    val file = group.image ?: return
    Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)) {
        AttachmentPreview(file, if (group.sending) null else ({ group.image = null }))
    }
}

/** Keep image-only messages visible while the authenticated thumbnail is being read. */
@Composable
internal fun CloudMedia(
    ids: List<String>, labels: Map<String, String>, ready: Boolean, mine: Boolean,
    load: suspend (String, Boolean) -> TaskAttachment?
) {
    val edge = if (ids.size == 1) 156.dp else 118.dp
    val latest by rememberUpdatedState(load)
    LazyRow(Modifier.fillMaxWidth().padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, if (mine) Alignment.End else Alignment.Start)) {
        items(ids.distinct(), key = { it }) { id ->
            var retry by remember { mutableIntStateOf(0) }
            var file by remember(id, ready, retry) { mutableStateOf<TaskAttachment?>(null) }
            var done by remember(id, ready, retry) { mutableStateOf(false) }
            var failure by remember(id, ready, retry) { mutableStateOf<String?>(null) }
            LaunchedEffect(id, ready, retry) {
                if (ready) {
                    try {
                        file = latest(id, true)?.takeIf { it.isImagePreview() }
                    } catch (error: java.io.IOException) {
                        failure = error.message
                    }
                    done = true
                }
            }
            val item = file
            val colors = MaterialTheme.colorScheme
            if (item != null) {
                AttachmentPreview(item, edge = edge, original = { latest(id, false) })
            } else {
                val canRetry = done && failure != tr(R.string.lite_image_unsupported) &&
                    failure != tr(R.string.lite_image_size)
                Surface(onClick = { retry++ }, enabled = canRetry, shape = RoundedCornerShape(13.dp),
                    color = colors.surfaceContainerHigh, modifier = Modifier.size(edge)) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(if (done) Icons.AutoMirrored.Rounded.InsertDriveFile else Icons.Rounded.Image, null,
                            tint = colors.onSurfaceVariant)
                        if (done) {
                            Text(labels[id] ?: tr(R.string.lite_file), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall)
                            failure?.let { Text(it, style = MaterialTheme.typography.labelSmall, maxLines = 2,
                                overflow = TextOverflow.Ellipsis) }
                            if (canRetry) Text(tr(R.string.wb_retry), style = MaterialTheme.typography.labelMedium, color = colors.primary)
                        }
                    }
                }
            }
        }
    }
}
