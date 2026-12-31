package dev.armyja.cindylite.ui

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import dev.armyja.cindylite.tasks.TaskAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

@Composable
fun rememberAttachmentPicker(
    maxBytes: Int,
    onPicked: (TaskAttachment) -> Unit,
    onError: (String) -> Unit
): (Boolean) -> Unit {
    val resolver = LocalContext.current.applicationContext.contentResolver
    val scope = rememberCoroutineScope()
    val remaining by rememberUpdatedState(maxBytes.coerceIn(0, TaskAttachment.MAX_BYTES))
    val picked by rememberUpdatedState(onPicked)
    val report by rememberUpdatedState(onError)
    var imagesOnly by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            busy = false
            return@rememberLauncherForActivityResult
        }
        busy = true
        val limit = remaining
        val image = imagesOnly
        scope.launch {
            val attachment = try {
                withContext(Dispatchers.IO) { readAttachment(resolver, uri, image, limit) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: InvalidAttachment) {
                report(e.reason)
                return@launch
            } catch (_: Exception) {
                report("无法读取所选文件，请重新选择")
                return@launch
            } finally {
                busy = false
            }
            if (attachment.bytes.size > remaining) report(oversizeMessage(remaining))
            else picked(attachment)
        }
    }
    return { image ->
        when {
            busy -> report("请等待当前附件读取完成")
            remaining == 0 -> report(oversizeMessage(remaining))
            else -> {
                imagesOnly = image
                busy = true
                try {
                    launcher.launch(arrayOf(if (image) "image/*" else "*/*"))
                } catch (_: RuntimeException) {
                    busy = false
                    report("无法打开系统文件选择器")
                }
            }
        }
    }
}

private class InvalidAttachment(val reason: String) : IOException(reason)

private fun oversizeMessage(limit: Int): String {
    if (limit <= 0) return "已达到附件大小上限，请先移除其他附件"
    val size = when {
        limit % 1048576 == 0 -> (limit / 1048576).toString() + " MiB"
        limit >= 1024 -> (limit / 1024).toString() + " KiB"
        else -> "$limit 字节"
    }
    return "文件太大，本次最多还可添加 $size"
}

private val unsafeNameChars = Regex("""[\p{Cc}\p{Cf}\p{Zl}\p{Zp}<>:"/\\|?*]""")
private val mediaType = Regex("""[a-z0-9][a-z0-9.+_-]{0,63}/[a-z0-9][a-z0-9.+_-]{0,127}""")

private fun attachmentName(raw: String?): String {
    val name = raw.orEmpty().substringAfterLast('/').substringAfterLast('\\')
        .replace(unsafeNameChars, "_").trim { it.isWhitespace() || it == '.' }.ifBlank { "附件" }
    val limit = TaskAttachment.MAX_NAME_BYTES
    if (name.toByteArray().size <= limit) return name
    // Keep a short extension and stop on a complete Unicode character.
    val suffix = name.substringAfterLast('.', "").takeIf { it.length in 1..16 }?.let { ".$it" }.orEmpty()
    val bytes = name.removeSuffix(suffix).toByteArray()
    var end = limit - suffix.toByteArray().size
    while (bytes[end].toInt() and 0xc0 == 0x80) end--
    return bytes.decodeToString(0, end).trimEnd { it.isWhitespace() || it == '.' } + suffix
}

private suspend fun readAttachment(
    resolver: ContentResolver, uri: Uri, image: Boolean, limit: Int
): TaskAttachment {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) {
        throw InvalidAttachment("请使用系统文件选择器选择文件")
    }
    if (limit <= 0) throw InvalidAttachment(oversizeMessage(limit))
    var displayName: String? = null
    var declaredSize: Long? = null
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    resolver.query(uri, columns, null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val size = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (name >= 0 && !cursor.isNull(name)) displayName = cursor.getString(name)
            if (size >= 0 && !cursor.isNull(size)) declaredSize = cursor.getLong(size).takeIf { it >= 0 }
        }
    }
    val expected = declaredSize
    if (expected != null && expected > limit) throw InvalidAttachment(oversizeMessage(limit))
    val name = attachmentName(displayName)
    val mime = resolver.getType(uri)?.substringBefore(';')?.trim()?.lowercase()
        ?.takeIf { it != "application/octet-stream" && mediaType.matches(it) }
        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"
    if (image && !mime.startsWith("image/")) throw InvalidAttachment("请选择图片文件")

    val input = resolver.openInputStream(uri) ?: throw InvalidAttachment("无法打开所选文件")
    val bytes = input.use { stream ->
        val buffer = ByteArray(8192)
        val output = ByteArrayOutputStream(minOf(limit, buffer.size))
        // A provider may omit or misreport SIZE. Probe one byte beyond the limit, never send a prefix.
        while (true) {
            currentCoroutineContext().ensureActive()
            val left = limit - output.size()
            val count = stream.read(buffer, 0, minOf(left + 1, buffer.size))
            if (count < 0) break
            if (count == 0) throw InvalidAttachment("文件读取中断，请重新选择")
            if (count > left) throw InvalidAttachment(oversizeMessage(limit))
            output.write(buffer, 0, count)
        }
        if (expected != null && output.size().toLong() != expected) {
            throw InvalidAttachment("文件大小已变化，请重新选择")
        }
        if (output.size() == 0) throw InvalidAttachment("不能添加空文件")
        output.toByteArray()
    }
    return TaskAttachment(name, mime, bytes)
}
