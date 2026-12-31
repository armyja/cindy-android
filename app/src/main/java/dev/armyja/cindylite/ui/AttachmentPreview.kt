package dev.armyja.cindylite.ui

import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material.icons.rounded.ZoomOut
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.armyja.cindylite.tasks.TaskAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private val previewMimes = setOf("image/jpeg", "image/jpg", "image/png", "image/webp", "image/gif",
    "image/bmp", "image/avif", "image/heif", "image/heic")
private val previewExtensions = setOf("jpeg", "jpg", "png", "webp", "gif", "bmp", "avif", "heif", "heic")

internal fun TaskAttachment.isImagePreview(): Boolean {
    if (bytes.size !in 1..TaskAttachment.MAX_BYTES) return false
    return when (mime.substringBefore(';').trim().lowercase()) {
        in previewMimes -> true
        "", "application/octet-stream", "image/*" -> name.substringAfterLast('.', "").lowercase() in previewExtensions
        else -> false
    }
}

// Serialize large decodes across the composer and chats. A closed dialog never retains a full bitmap.
private val previewDecoder = Dispatchers.Default.limitedParallelism(1)

private fun decodePreview(bytes: ByteArray, maxEdge: Int): ImageBitmap? {
    if (bytes.size !in 1..TaskAttachment.MAX_BYTES) return null
    return try {
        // ImageDecoder applies EXIF orientation (including mirror flags) before display on API 28+.
        val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            if (info.mimeType !in previewMimes || w !in 1..32_768 || h !in 1..32_768 ||
                w.toLong() * h > 64_000_000L) throw IOException("Unsupported preview dimensions")
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            val scale = maxEdge.toFloat() / maxOf(w, h)
            if (scale < 1f) decoder.setTargetSize((w * scale).roundToInt().coerceAtLeast(1),
                (h * scale).roundToInt().coerceAtLeast(1))
        }.asImageBitmap()
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }
}

private class Preview(val image: ImageBitmap?)

@Composable
private fun preview(bytes: ByteArray, maxEdge: Int): Preview? {
    var decoded by remember(bytes, maxEdge) { mutableStateOf<Preview?>(null) }
    LaunchedEffect(bytes, maxEdge) {
        decoded = withContext(previewDecoder) { Preview(decodePreview(bytes, maxEdge)) }
    }
    return decoded
}

@Composable
internal fun AttachmentPreview(file: TaskAttachment, onRemove: (() -> Unit)? = null) {
    var expanded by remember(file.bytes) { mutableStateOf(false) }
    val thumbnail = preview(file.bytes, 320)
    val photo = thumbnail?.image
    val shape = RoundedCornerShape(13.dp)
    val colors = MaterialTheme.colorScheme
    Box(Modifier.size(72.dp).clip(shape).background(colors.surfaceContainerHigh)
        .border(1.dp, colors.outlineVariant.copy(alpha = .6f), shape)) {
        Box(Modifier.fillMaxSize().clickable(enabled = photo != null, onClickLabel = "查看大图") {
            expanded = true
        }, contentAlignment = Alignment.Center) {
            when {
                photo != null -> Image(photo, "待发送图片，${file.name}", Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop)
                thumbnail == null -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Rounded.BrokenImage, file.name, Modifier.size(21.dp), tint = colors.onSurfaceVariant)
                    Text("无法预览", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            }
        }
        if (onRemove != null) IconButton(onClick = onRemove, modifier = Modifier.align(Alignment.TopEnd).size(34.dp)) {
            Icon(Icons.Rounded.Close, "移除图片，${file.name}", Modifier.size(23.dp)
                .background(Color.Black.copy(alpha = .65f), CircleShape).padding(4.dp), tint = Color.White)
        }
    }
    if (expanded && photo != null) PreviewDialog(file, photo) { expanded = false }
}

@Composable
private fun PreviewDialog(file: TaskAttachment, thumb: ImageBitmap, dismiss: () -> Unit) {
    val full = preview(file.bytes, 2048)
    val photo = full?.image ?: thumb
    val zoom = remember(file.bytes) { PreviewZoom() }
    val enlarged by remember(zoom) { derivedStateOf { zoom.scale > 1f } }
    Dialog(onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = dismiss) { Icon(Icons.Rounded.Close, "关闭预览", tint = Color.White) }
                Text(file.name, Modifier.weight(1f), color = Color.White, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                IconButton(onClick = { zoom.toggle(photo) }) {
                    Icon(if (enlarged) Icons.Rounded.ZoomOut else Icons.Rounded.ZoomIn,
                        if (enlarged) "还原大小" else "放大图片", tint = Color.White)
                }
            }
            val latest by rememberUpdatedState(photo)
            Box(Modifier.fillMaxWidth().weight(1f).clipToBounds().onSizeChanged { zoom.resize(it) }
                .pointerInput(zoom) {
                    detectTapGestures(onDoubleTap = { zoom.toggle(latest, it) }, onTap = { dismiss() })
                }.pointerInput(zoom) {
                    detectTransformGestures { centroid, pan, factor, _ ->
                        zoom.transform(latest, centroid, pan, factor)
                    }
                }) {
                Image(photo, file.name, Modifier.fillMaxSize().graphicsLayer {
                    scaleX = zoom.scale
                    scaleY = zoom.scale
                    translationX = zoom.offset.x
                    translationY = zoom.offset.y
                }, contentScale = ContentScale.Fit)
                if (full == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter), color = Color.White,
                        trackColor = Color.White.copy(alpha = .18f))
                } else if (full.image == null) {
                    Text("只能显示缩略图", Modifier.align(Alignment.BottomCenter).padding(12.dp),
                        color = Color.White, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

private class PreviewZoom {
    private var viewport = IntSize.Zero
    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    private val center get() = Offset(viewport.width / 2f, viewport.height / 2f)

    fun resize(size: IntSize) {
        viewport = size
        scale = 1f
        offset = Offset.Zero
    }

    fun toggle(photo: ImageBitmap, focus: Offset = center) {
        if (scale > 1f) resize(viewport) else transform(photo, focus, Offset.Zero, 3f)
    }

    fun transform(photo: ImageBitmap, focus: Offset, pan: Offset, factor: Float) {
        val next = (scale * factor).coerceIn(1f, 6f)
        val pivot = focus - center
        val position = pivot + (offset - pivot) * (next / scale) + pan
        // Keep the pinch center stationary. Disable panning into any letterboxed edge.
        val fit = minOf(viewport.width.toFloat() / photo.width, viewport.height.toFloat() / photo.height)
        val x = ((photo.width * fit * next - viewport.width) / 2f).coerceAtLeast(0f)
        val y = ((photo.height * fit * next - viewport.height) / 2f).coerceAtLeast(0f)
        scale = next
        offset = Offset(position.x.coerceIn(-x, x), position.y.coerceIn(-y, y))
    }
}
