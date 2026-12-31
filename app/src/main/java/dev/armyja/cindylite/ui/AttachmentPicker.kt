package dev.armyja.cindylite.ui

import android.Manifest
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import dev.armyja.cindylite.tasks.TaskAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID

@Composable
fun rememberAttachmentPicker(
    maxBytes: Int,
    onPicked: (TaskAttachment) -> Unit,
    onError: (String) -> Unit,
    allowVideo: Boolean = false
): (Boolean) -> Unit {
    val resolver = LocalContext.current.applicationContext.contentResolver
    val scope = rememberCoroutineScope()
    val remaining by rememberUpdatedState(maxBytes.coerceIn(0, TaskAttachment.MAX_BYTES))
    val picked by rememberUpdatedState(onPicked)
    val report by rememberUpdatedState(onError)
    var busy by remember { mutableStateOf(false) }
    fun handle(uri: Uri?, media: Boolean) {
        if (uri == null) {
            busy = false
            return
        }
        busy = true
        val limit = remaining
        scope.launch {
            val attachment = try {
                withContext(Dispatchers.IO) { readAttachment(resolver, uri, media, limit, allowVideo) }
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
    val documents = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { handle(it, false) }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { handle(it, true) }
    return { media ->
        when {
            busy -> report("请等待当前附件读取完成")
            remaining == 0 -> report(oversizeMessage(remaining))
            else -> {
                busy = true
                try {
                    if (media) {
                        // The AndroidX contract falls back to OpenDocument on older systems.
                        val type = if (allowVideo) ActivityResultContracts.PickVisualMedia.ImageAndVideo
                            else ActivityResultContracts.PickVisualMedia.ImageOnly
                        photos.launch(PickVisualMediaRequest(type))
                    } else documents.launch(arrayOf("*/*"))
                } catch (_: RuntimeException) {
                    busy = false
                    report("无法打开系统文件选择器")
                }
            }
        }
    }
}

class TaskCameraProvider : FileProvider()

private const val PhotoGrants = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
private object FullPhoto : ActivityResultContracts.TakePicture() {
    override fun createIntent(context: Context, input: Uri): Intent =
        super.createIntent(context, input).apply {
            clipData = ClipData.newRawUri("photo", input)
            addFlags(PhotoGrants)
        }
}

private val cameraName = Regex("""photo-[a-f0-9-]{36}\.jpg""")

@Composable
fun rememberTaskCamera(
    maxBytes: Int,
    onPicked: (TaskAttachment) -> Unit,
    onError: (String) -> Unit
): () -> Unit {
    val app = LocalContext.current.applicationContext
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    val remaining by rememberUpdatedState(maxBytes.coerceIn(0, TaskAttachment.MAX_BYTES))
    val picked by rememberUpdatedState(onPicked)
    val report by rememberUpdatedState(onError)
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun directory() = File(app.cacheDir, "task-camera")
    fun photoUri(file: File) = FileProvider.getUriForFile(app, app.packageName + ".task.camera", file)
    suspend fun remove(name: String) = withContext(NonCancellable + Dispatchers.IO) {
        if (cameraName.matches(name)) {
            val file = File(directory(), name)
            runCatching { app.revokeUriPermission(photoUri(file), PhotoGrants) }
            file.delete()
        }
    }

    LaunchedEffect(app) {
        try {
            // Recover any abandoned cache files after process death. Keep a restored capture intact.
            val active = pending
            withContext(Dispatchers.IO) {
                val cutoff = System.currentTimeMillis() - 3_600_000L
                directory().listFiles()?.forEach { file ->
                    if (file.name != active && cameraName.matches(file.name) && file.lastModified() < cutoff) {
                        file.delete()
                    }
                }
            }
            awaitCancellation()
        } finally {
            if (activity?.isChangingConfigurations != true) pending?.let { remove(it) }
        }
    }

    val camera = rememberLauncherForActivityResult(FullPhoto) { accepted ->
        val name = pending
        pending = null
        busy = name != null
        if (name == null) return@rememberLauncherForActivityResult
        val limit = remaining
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val attachment = try {
                if (!accepted || !cameraName.matches(name)) return@launch
                withContext(Dispatchers.IO) {
                    val uri = photoUri(File(directory(), name))
                    val file = readAttachment(app.contentResolver, uri, true, limit)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(file.bytes, 0, file.bytes.size, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outMimeType != "image/jpeg") {
                        throw InvalidAttachment("相机未返回有效的 JPEG 照片，请重新拍摄")
                    }
                    file
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: InvalidAttachment) {
                report(e.reason)
                return@launch
            } catch (_: Exception) {
                report("无法读取拍摄的照片，请重新拍摄")
                return@launch
            } finally {
                remove(name)
                busy = false
            }
            currentCoroutineContext().ensureActive()
            if (attachment.bytes.size > remaining) report(oversizeMessage(remaining))
            else picked(attachment)
        }
    }
    fun capture() {
        busy = true
        scope.launch {
            val name = "photo-" + UUID.randomUUID() + ".jpg"
            var launched = false
            try {
                val uri = withContext(Dispatchers.IO) {
                    val dir = directory()
                    if (!dir.isDirectory && !dir.mkdirs()) throw IOException()
                    val file = File(dir, name)
                    if (!file.createNewFile()) throw IOException()
                    photoUri(file)
                }
                pending = name
                camera.launch(uri)
                launched = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                report("无法打开系统相机，请检查相机权限和存储空间")
            } finally {
                if (!launched) {
                    pending = null
                    remove(name)
                    busy = false
                }
            }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) capture() else {
            busy = false
            report("拍照需要相机权限，也可以从相册选择图片")
        }
    }
    return {
        when {
            busy || pending != null -> report("请先完成当前拍摄")
            remaining == 0 -> report(oversizeMessage(remaining))
            ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED ->
                capture()
            else -> {
                busy = true
                try {
                    permission.launch(Manifest.permission.CAMERA)
                } catch (_: RuntimeException) {
                    busy = false
                    report("无法申请相机权限")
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
    resolver: ContentResolver, uri: Uri, media: Boolean, limit: Int, allowVideo: Boolean = false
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
    if (media && !mime.startsWith("image/") && !(allowVideo && mime.startsWith("video/"))) {
        throw InvalidAttachment(if (allowVideo) "请选择图片或视频" else "请选择图片文件")
    }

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
