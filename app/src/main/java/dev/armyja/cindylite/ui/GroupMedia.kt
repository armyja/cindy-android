package dev.armyja.cindylite.ui

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.tasks.TaskAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun GroupMediaPicker(group: Conversations) {
    val context = LocalContext.current
    val picker = rememberAttachmentPicker(TaskAttachment.MAX_BYTES, { file ->
        if (!group.sending) group.image = file
    }, { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() })
    IconButton(onClick = { picker(true) }, enabled = !group.sending && group.ready) {
        Icon(Icons.Rounded.Image, "选择群聊图片", tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
internal fun GroupPreview(group: Conversations) {
    val file = group.image ?: return
    val thumbnail = produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, file) {
        value = withContext(Dispatchers.IO) {
            val source = file.bytes
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(source, 0, source.size, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return@withContext null
            opts.inJustDecodeBounds = false
            while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize.coerceAtLeast(1) > 320) {
                opts.inSampleSize = opts.inSampleSize.coerceAtLeast(1) * 2
            }
            BitmapFactory.decodeByteArray(source, 0, source.size, opts)?.asImageBitmap()
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        thumbnail.value?.let { Image(it, "待发送图片", Modifier.size(64.dp).clip(RoundedCornerShape(12.dp))) }
        Text(file.name, Modifier.weight(1f).padding(horizontal = 10.dp), style = MaterialTheme.typography.bodySmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        IconButton(onClick = { group.image = null }, enabled = !group.sending) {
            Icon(Icons.Rounded.Close, "移除图片")
        }
    }
}
