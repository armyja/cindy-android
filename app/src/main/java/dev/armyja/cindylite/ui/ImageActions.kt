package dev.armyja.cindylite.ui

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.TaskAttachment
import dev.armyja.cindylite.tr
import kotlinx.coroutines.*
import java.io.IOException

internal data class ImageExport(val name: String, val mime: String)

internal fun imageExport(file: TaskAttachment, preview: Boolean): ImageExport? {
    if (!file.isImagePreview()) return null
    val ext = file.name.substringAfterLast('.', "").lowercase()
    val type = when (val raw = file.mime.substringBefore(';').trim().lowercase()) {
        "", "image/*", "application/octet-stream" -> if (ext == "jpg") "image/jpeg" else "image/$ext"
        "image/jpg" -> "image/jpeg"
        else -> raw
    }
    val suffix = if (type == "image/jpeg") "jpg" else type.substringAfter('/')
    val base = file.name.substringBeforeLast('.', file.name)
        .takeIf { outgoingName(it) && it.toByteArray().size <= 180 } ?: "image"
    return ImageExport(if (preview) "$base-preview.$suffix" else "$base.$suffix", type)
}

@RequiresApi(29)
private suspend fun saveToPictures(context: Context, image: ImageExport, bytes: ByteArray) {
    val resolver = context.contentResolver
    val metadata = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, image.name)
        put(MediaStore.Images.Media.MIME_TYPE, image.mime)
        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Cindy Lite")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val own = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, metadata) ?: throw IOException()
    try {
        resolver.openOutputStream(own, "w")?.use { it.write(bytes) } ?: throw IOException()
        currentCoroutineContext().ensureActive()
        val ready = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        if (resolver.update(own, ready, null, null) != 1) throw IOException()
    } catch (e: Exception) {
        // This URI came directly from our pending insert, never from a picker or a message.
        try { resolver.delete(own, null, null) } catch (_: Exception) { }
        throw e
    }
}

@Composable
internal fun ImageActions(file: TaskAttachment?, preview: Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val export = remember(file?.bytes, preview) { file?.let { imageExport(it, preview) } }
    var busy by remember { mutableStateOf(false) }
    fun notifyUser(label: Int) = Toast.makeText(context, tr(label), Toast.LENGTH_SHORT).show()
    fun perform(share: Boolean, action: suspend () -> Unit) {
        busy = true
        scope.launch {
            try {
                action()
                if (!share) notifyUser(R.string.delivery_saved)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notifyUser(if (share) R.string.share_failed else R.string.delivery_failed)
            } finally {
                busy = false
            }
        }
    }
    // Android 9 uses the system document picker without requesting a storage permission.
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(
        export?.mime ?: "image/*")) { target ->
        busy = false
        if (target != null && file != null && validDeliverySaveUri(target.toString())) perform(false) {
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(target, "w")?.use { it.write(file.bytes) }
                    ?: throw IOException()
            }
        }
    }
    val enabled = !busy && export != null
    IconButton({
        if (export != null && file != null) {
            if (Build.VERSION.SDK_INT >= 29) perform(false) {
                withContext(Dispatchers.IO) { saveToPictures(context, export, file.bytes) }
            } else try {
                busy = true
                picker.launch(export.name)
            } catch (_: RuntimeException) {
                busy = false
                notifyUser(R.string.delivery_failed)
            }
        }
    }, enabled = enabled) {
        Icon(Icons.Rounded.Download, tr(if (preview) R.string.save_preview else R.string.save_picture))
    }
    IconButton({
        if (export != null && file != null) perform(true) {
            shareFile(context, export.name, file.bytes.size.toLong(), export.mime,
                { lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }) { sink ->
                withContext(Dispatchers.IO) { sink.write(file.bytes) }
            }
        }
    }, enabled = enabled) {
        Icon(Icons.Rounded.Share, tr(if (preview) R.string.share_preview else R.string.share_picture))
    }
}
