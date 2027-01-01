package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.tr

@Composable
internal fun FilePill(file: MessageAttachment, enabled: Boolean, removing: Boolean, action: () -> Unit) {
    InputChip(selected = removing, onClick = action, enabled = enabled, shape = CircleShape,
        label = { Text(file.name, Modifier.widthIn(max = if (removing) 135.dp else 230.dp), maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis) },
        leadingIcon = {
            Icon(when {
                file.video -> Icons.Rounded.PlayCircle
                file.image -> Icons.Rounded.Image
                else -> Icons.Rounded.AttachFile
            }, if (file.video) tr(R.string.task_video) else null, Modifier.size(18.dp))
        },
        trailingIcon = if (removing) ({
            Icon(Icons.Rounded.Close, tr(R.string.chat_remove_attachment), Modifier.size(16.dp))
        }) else null)
}

@Composable
internal fun MessageFiles(
    owner: String, files: List<MessageAttachment>, vm: LiteModel?, localPictures: Boolean
) {
    val pictures = files.mapNotNull { it.ref?.takeIf(::isManagedImageUrl) }.distinct()
    if (!localPictures && pictures.isNotEmpty() && vm != null) key(vm.visit, vm.sessionRpc) {
        CloudMedia(pictures, emptyMap(), vm.connected && !vm.verifyingLink, true, taskGallery = true,
            sizeOf = vm::taskPictureSize) { url, thumbnail, _ -> vm.taskPicture(owner, url, thumbnail) }
    }
    for (file in files) {
        if (file.image && !file.video && (localPictures || vm != null && file.ref in pictures)) continue
        key(vm?.visit, owner, file) {
            var playing by rememberSaveable { mutableStateOf(false) }
            val pending = owner.startsWith("pending/")
            FilePill(file, !pending && vm != null, false) {
                if (file.video && vm != null && vm.workerPreview == null) playing = true
                else vm?.notices?.trySend(tr(R.string.task_file_unavailable))
            }
            if (playing && vm != null) {
                TaskVideoDialog(file.name, { playing = false }) { sink, progress ->
                    vm.downloadVideo(owner, file, null, sink, progress)
                }
            }
        }
    }
}
