package dev.armyja.cindylite.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.DeliveredFile
import dev.armyja.cindylite.tr
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal fun validDeliverySaveUri(value: String): Boolean {
    if (!value.startsWith("content://")) return false
    if (value.any { it.isISOControl() || it.category == CharCategory.FORMAT ||
            it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) return false
    val rest = value.removePrefix("content://")
    val authority = rest.substringBefore('/')
    return authority.isNotBlank() && '/' in rest
}

/** Publish only from a complete staged stream and always close the destination stream. */
internal suspend fun saveDeliveryStream(
    input: InputStream,
    open: () -> OutputStream?
) {
    val stream = open() ?: throw IOException()
    stream.use { out ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n == -1) break
            out.write(buffer, 0, n)
        }
    }
}

// Keep staging private even if the process dies in the document picker. On Android an
// unlinked file survives until both descriptors are closed. No scheduled cleanup needed.
internal suspend fun stageDelivery(
    directory: () -> File, expected: Long, receive: suspend (OutputStream) -> Unit,
    publish: suspend (InputStream) -> Unit
) {
    val caller = currentCoroutineContext().minusKey(Job)
    withContext(Dispatchers.IO) {
        val tmp = File.createTempFile("transfer-", ".part", directory())
        var linked = true
        try {
            tmp.inputStream().use { source ->
                tmp.outputStream().use { sink ->
                    if (!tmp.delete()) throw IOException()
                    linked = false
                    withContext(caller) { receive(sink) }
                    if (sink.channel.size() != expected) throw IOException()
                }
                ensureActive()
                withContext(caller) { publish(source) }
            }
        } finally {
            if (linked) tmp.delete()
        }
    }
}

@Stable
internal class FileTransfers {
    var active by mutableStateOf<String?>(null)
    var percent by mutableIntStateOf(0)
    var selecting: CompletableDeferred<Uri?>? = null
    var job: Job? = null
    lateinit var start: (String, String, DeliveredFile) -> Unit
}

@Composable
internal fun rememberFileTransfers(vm: LiteModel): FileTransfers {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val state = remember { FileTransfers() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val pending = state.selecting
        if (pending != null) pending.complete(result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK })
    }
    state.start = start@{ key, rowId, file ->
        if (state.active != null) return@start
        val opened = vm.visit
        state.active = key
        state.percent = 0
        state.job = scope.launch {
            try {
                stageDelivery({ context.cacheDir }, file.size, { output ->
                    vm.downloadTaskFile(rowId, file, output) { size, total ->
                        state.percent = (100 * size / total).toInt()
                    }
                }) { input ->
                    val answer = CompletableDeferred<Uri?>()
                    state.selecting = answer
                    val mime = MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(file.name.substringAfterLast('.', "").lowercase())
                    picker.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = mime ?: "application/octet-stream"
                        putExtra(Intent.EXTRA_TITLE, file.name)
                    })
                    val target = answer.await() ?: return@stageDelivery
                    if (!validDeliverySaveUri(target.toString()) || vm.visit !== opened) throw IOException()
                    withContext(Dispatchers.IO) {
                        saveDeliveryStream(input, { context.contentResolver.openOutputStream(target, "w") })
                    }
                    vm.notices.trySend(tr(R.string.delivery_saved))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                vm.notices.trySend(tr(R.string.delivery_failed))
            } finally {
                state.active = null
                state.selecting = null
                state.job = null
            }
        }
    }
    return state
}

@Composable
internal fun DeliveredFileCard(
    key: String, owner: String, file: DeliveredFile, transfers: FileTransfers?, connected: Boolean
) {
    val context = LocalContext.current
    val active = transfers?.active == key
    val enabled = transfers != null && (active || connected && transfers.active == null)
    val size = remember(file.size, context) { Formatter.formatShortFileSize(context, file.size) }
    val action = tr(if (active) R.string.delivery_cancel else R.string.delivery_save)
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.padding(vertical = 3.dp).widthIn(max = 424.dp).fillMaxWidth(),
        shape = RoundedCornerShape(16.dp), color = colors.surfaceContainer) {
        Row(Modifier.clickable(enabled = enabled, role = Role.Button, onClickLabel = action) {
            if (active) transfers?.job?.cancel() else transfers?.start?.invoke(key, owner, file)
        }.padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(when (file.name.substringAfterLast('.').lowercase()) {
                "apk" -> Icons.Rounded.Android
                "pdf" -> Icons.Rounded.PictureAsPdf
                "zip", "tar", "gz", "7z" -> Icons.Rounded.FolderZip
                else -> Icons.AutoMirrored.Rounded.InsertDriveFile
            }, null, Modifier.size(26.dp), tint = colors.primary)
            Column(Modifier.weight(1f)) {
                Text(file.name, style = MaterialTheme.typography.titleSmall, maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis)
                val subtitle = file.title?.takeIf { it != file.name }
                Text(when {
                    active -> "$size · ${transfers?.percent}%"
                    subtitle != null -> "$size · $subtitle"
                    else -> size
                }, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(if (active) Icons.Rounded.Close else Icons.Rounded.Download, action, Modifier.size(22.dp),
                tint = if (enabled) colors.primary else colors.onSurfaceVariant.copy(alpha = .5f))
        }
    }
}
