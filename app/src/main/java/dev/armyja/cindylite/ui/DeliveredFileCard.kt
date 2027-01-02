package dev.armyja.cindylite.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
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
import dev.armyja.cindylite.ChatVisit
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

internal class TransferRequest(
    val name: String, val size: Long, val download: VideoDownload,
    val canSave: () -> Boolean, val canShare: () -> Boolean
)

@Stable
internal open class TransferActions {
    var active by mutableStateOf<String?>(null)
    var percent by mutableIntStateOf(0)
    var selecting: CompletableDeferred<Uri?>? = null
    var job: Job? = null
    lateinit var transfer: (String, TransferRequest, Boolean) -> Unit
}

internal class FileTransfers : TransferActions() {
    lateinit var start: (String, String, DeliveredFile, Boolean) -> Unit
}

@Composable
internal fun rememberFileTransfers(vm: LiteModel) = rememberFileTransfers(
    visit = { vm.visit }, download = vm::downloadTaskFile, canShare = vm::canShareDelivery,
    notice = { vm.notices.trySend(tr(it)) }
)

@Composable
internal fun rememberFileTransfers(
    visit: () -> ChatVisit,
    download: suspend (String, DeliveredFile, OutputStream, (Long, Long) -> Unit) -> Unit,
    canShare: (ChatVisit, String, DeliveredFile) -> Boolean,
    notice: (Int) -> Unit
): FileTransfers {
    val state = remember { FileTransfers() }
    BindTransferActions(state, notice)
    state.start = { key, rowId, file, share ->
        val opened = visit()
        state.transfer(key, TransferRequest(file.name, file.size,
            { output, progress -> download(rowId, file, output, progress) },
            { visit() === opened }, { canShare(opened, rowId, file) }), share)
    }
    return state
}

@Composable
internal fun BindTransferActions(state: TransferActions, notice: (Int) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val pending = state.selecting
        if (pending != null) pending.complete(result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK })
    }
    state.transfer = start@{ key, file, share ->
        if (state.active != null) return@start
        state.active = key
        state.percent = 0
        state.job = scope.launch {
            try {
                val receive: suspend (OutputStream) -> Unit = { output ->
                    file.download(output) { size, total ->
                        state.percent = (100 * size / total).toInt()
                    }
                }
                val mime = fileMime(file.name)
                if (share) {
                    shareFile(context, file.name, file.size, mime, file.canShare, receive)
                    return@launch
                }
                stageDelivery({ context.cacheDir }, file.size, receive) { input ->
                    val answer = CompletableDeferred<Uri?>()
                    state.selecting = answer
                    picker.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = mime
                        putExtra(Intent.EXTRA_TITLE, file.name)
                    })
                    val target = answer.await() ?: return@stageDelivery
                    if (!validDeliverySaveUri(target.toString()) || !file.canSave()) throw IOException()
                    withContext(Dispatchers.IO) {
                        saveDeliveryStream(input, { context.contentResolver.openOutputStream(target, "w") })
                    }
                    notice(R.string.delivery_saved)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ensureActive()
                notice(if (share) R.string.share_failed else R.string.delivery_failed)
            } finally {
                state.active = null
                state.selecting = null
                state.job = null
            }
        }
    }
}

@Composable
internal fun DeliveredFileCard(
    key: String, owner: String, file: DeliveredFile, transfers: FileTransfers?, connected: Boolean,
    controller: LiteModel? = null
) {
    val context = LocalContext.current
    val active = transfers?.active == key
    val video = controller != null && dev.armyja.cindylite.tasks.isVideoFile(file.name)
    var playing by androidx.compose.runtime.saveable.rememberSaveable(key, file) { mutableStateOf(false) }
    if (video && playing) {
        TaskVideoDialog(file.name, { playing = false }) { sink, progress ->
            controller.downloadVideo(owner, null, file, sink, progress)
        }
    }
    val enabled = transfers != null && (active || connected && transfers.active == null)
    val size = remember(file.size, context) { Formatter.formatShortFileSize(context, file.size) }
    val action = tr(if (active) R.string.delivery_cancel else R.string.delivery_save)
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.padding(vertical = 3.dp).widthIn(max = 424.dp).fillMaxWidth(),
        shape = RoundedCornerShape(16.dp), color = colors.surfaceContainer) {
        Row(Modifier.clickable(enabled = enabled, role = Role.Button,
            onClickLabel = if (video && !active) tr(R.string.video_play) else action) {
            if (active) transfers?.job?.cancel() else if (video) playing = true
            else transfers?.start?.invoke(key, owner, file, false)
        }.padding(start = 14.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(if (video) Icons.Rounded.PlayCircle else when (file.name.substringAfterLast('.').lowercase()) {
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
            Row {
                if (!active) IconButton({
                    transfers?.start?.invoke(key, owner, file, true)
                }, enabled = enabled) {
                    Icon(Icons.Rounded.Share, tr(R.string.share_file), Modifier.size(20.dp))
                }
                IconButton({
                    if (active) transfers?.job?.cancel() else transfers?.start?.invoke(key, owner, file, false)
                }, enabled = enabled) {
                    Icon(if (active) Icons.Rounded.Close else Icons.Rounded.Download, action, Modifier.size(22.dp),
                        tint = if (enabled) colors.primary else colors.onSurfaceVariant.copy(alpha = .5f))
                }
            }
        }
    }
}
