package dev.armyja.cindylite.ui

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.tasks.TaskAttachment

@Composable
internal fun GroupMediaPicker(group: Conversations) {
    val context = LocalContext.current
    val picker = rememberAttachmentPicker(TaskAttachment.MAX_BYTES, { file ->
        if (!group.sending) group.image = file
    }, { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() })
    IconButton(onClick = { picker(true) }, enabled = !group.sending && group.ready) {
        Icon(Icons.Rounded.Image, "选择图片", tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
internal fun GroupPreview(group: Conversations) {
    val file = group.image ?: return
    Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)) {
        AttachmentPreview(file, if (group.sending) null else ({ group.image = null }))
    }
}
