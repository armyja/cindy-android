package dev.armyja.cindylite.ui

import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.tasks.TaskAttachment
import dev.armyja.cindylite.tasks.PictureSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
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

internal fun decodePreview(bytes: ByteArray, maxEdge: Int): ImageBitmap? {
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

private class Preview(val image: ImageBitmap?, val file: TaskAttachment? = null)

@Composable
private fun preview(bytes: ByteArray, maxEdge: Int): Preview? {
    var decoded by remember(bytes, maxEdge) { mutableStateOf<Preview?>(null) }
    LaunchedEffect(bytes, maxEdge) {
        decoded = withContext(previewDecoder) { Preview(decodePreview(bytes, maxEdge)) }
    }
    return decoded
}

internal data class PictureFrame(val width: Dp, val height: Dp)

/** Fit the oriented image into the available space without stretching its short side. */
internal fun pictureFrame(size: PictureSize?, maxWidth: Dp, maxHeight: Dp): PictureFrame {
    val ratio = if (size == null) 4f / 3f else size.width.toFloat() / size.height
    val width = minOf(maxWidth, maxHeight * ratio)
    return PictureFrame(width.coerceAtLeast(1.dp), minOf(maxHeight, width / ratio).coerceAtLeast(1.dp))
}

@Composable
internal fun AttachmentPreview(file: TaskAttachment, onRemove: (() -> Unit)? = null,
                               frame: PictureFrame? = null,
                               original: (suspend () -> TaskAttachment?)? = null,
                               description: String? = null,
                               thumbnailOverlay: (@Composable BoxScope.() -> Unit)? = null,
                               photoOverlay: (@Composable BoxScope.() -> Unit)? = null,
                               onRetry: (() -> Unit)? = null,
                               onSize: ((PictureSize) -> Unit)? = null) {
    var expanded by remember(file.bytes) { mutableStateOf(false) }
    val thumbnail = preview(file.bytes, if (original == null) 320 else 512)
    val photo = thumbnail?.image
    val shape = RoundedCornerShape(13.dp)
    val colors = MaterialTheme.colorScheme
    val actual = remember(photo) { photo?.let { PictureSize.of(it.width, it.height) } }
    if (actual != null && file.pictureSize == null) {
        val reported = remember(file.bytes) { arrayOfNulls<PictureSize>(1) }
        SideEffect {
            if (file.pictureSize == null) file.pictureSize = actual
            if (onSize != null && reported[0] != actual) {
                reported[0] = actual
                onSize(actual)
            }
        }
    }
    if (photo != null && original != null) LaunchedEffect(file.bytes, photo) {
        // Reuse the bounded, orientation-correct decode. No second decode or full-size write.
        if (file.previewTicket?.save(photo.asAndroidBitmap()) != null) file.previewTicket = null
    }
    val bounds = frame ?: remember(file.bytes) { pictureFrame(file.pictureSize, 124.dp, 72.dp) }
    val image = if (actual == null) bounds else pictureFrame(actual, bounds.width, bounds.height)
    val a11y = description?.takeIf { it.isNotBlank() } ?: if (original == null) {
        tr(R.string.wb_image_pending, file.name)
    } else tr(R.string.wb_chat_image, file.name)
    val decodeFailed = photo == null && thumbnail != null
    Box(Modifier.widthIn(min = if (onRemove == null) 0.dp else 36.dp).height(bounds.height),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(image.width, image.height).clip(shape)
            .then(if (photo == null) Modifier.background(colors.surfaceContainerHigh) else Modifier)
            .clickable(
                enabled = photo != null || (decodeFailed && onRetry != null),
                onClickLabel = tr(if (photo != null) R.string.wb_view_full else R.string.wb_retry)
            ) {
                if (photo != null) expanded = true else onRetry?.invoke()
            }, contentAlignment = Alignment.Center) {
            when {
                photo != null -> {
                    Image(photo, a11y, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    thumbnailOverlay?.invoke(this)
                }
                thumbnail == null -> Unit
                else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Rounded.BrokenImage, file.name, Modifier.size(21.dp), tint = colors.onSurfaceVariant)
                    Text(tr(R.string.wb_preview_failed), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    if (onRetry != null) {
                        Text(tr(R.string.wb_retry), style = MaterialTheme.typography.labelSmall, color = colors.primary)
                    }
                }
            }
        }
        if (onRemove != null) IconButton(onClick = onRemove, modifier = Modifier.align(Alignment.TopEnd).size(34.dp)) {
            Icon(Icons.Rounded.Close, tr(R.string.wb_image_remove, file.name), Modifier.size(23.dp)
                .background(Color.Black.copy(alpha = .65f), CircleShape).padding(4.dp), tint = Color.White)
        }
    }
    if (expanded && photo != null) PreviewDialog(file, photo, original, description, photoOverlay) { expanded = false }
}

@Composable
internal fun ComputerThumbnail(file: TaskAttachment, retry: () -> Unit) {
    val decoded = preview(file.bytes, 2048) ?: return
    val photo = decoded.image
    if (photo == null) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(tr(R.string.computer_preview_failed))
            TextButton(retry) { Text(tr(R.string.wb_retry)) }
        }
        return
    }
    ZoomablePhoto(file.name, photo, remember(photo) { PreviewZoom() }, Modifier.fillMaxSize())
}

@Composable
private fun ZoomablePhoto(name: String, photo: ImageBitmap, zoom: PreviewZoom, modifier: Modifier,
                          dismiss: (() -> Unit)? = null,
                          imageOverlay: (@Composable BoxScope.() -> Unit)? = null,
                          overlay: @Composable BoxScope.() -> Unit = {}) {
    val latest by rememberUpdatedState(photo)
    val onDismiss by rememberUpdatedState(dismiss)
    val density = LocalDensity.current
    Box(modifier.clipToBounds().onSizeChanged { zoom.resize(it) }
        .pointerInput(zoom) {
            detectTapGestures(onDoubleTap = { zoom.toggle(latest, it) }, onTap = { onDismiss?.invoke() })
        }.pointerInput(zoom) {
            detectTransformGestures { centroid, pan, factor, _ -> zoom.transform(latest, centroid, pan, factor) }
        }) {
        Image(photo, name, Modifier.fillMaxSize().graphicsLayer {
            scaleX = zoom.scale
            scaleY = zoom.scale
            translationX = zoom.offset.x
            translationY = zoom.offset.y
        }, contentScale = ContentScale.Fit)
        if (imageOverlay != null) {
            val viewport = zoom.viewportSize
            if (viewport.width > 0 && viewport.height > 0 && photo.width > 0 && photo.height > 0) {
                val fit = minOf(viewport.width.toFloat() / photo.width, viewport.height.toFloat() / photo.height)
                val drawWidth = with(density) { (photo.width * fit).toDp() }
                val drawHeight = with(density) { (photo.height * fit).toDp() }
                Box(
                    Modifier.size(drawWidth, drawHeight).align(Alignment.Center).graphicsLayer {
                        scaleX = zoom.scale
                        scaleY = zoom.scale
                        translationX = zoom.offset.x
                        translationY = zoom.offset.y
                    },
                    content = imageOverlay
                )
            }
        }
        overlay()
    }
}

@Composable
private fun PreviewDialog(file: TaskAttachment, thumb: ImageBitmap,
                          original: (suspend () -> TaskAttachment?)?,
                          description: String? = null,
                          photoOverlay: (@Composable BoxScope.() -> Unit)? = null,
                          dismiss: () -> Unit) {
    var attempt by remember(file.bytes) { mutableIntStateOf(0) }
    val full by produceState<Preview?>(null, file.bytes, attempt) {
        value = null
        val source = try {
            if (original == null) file else original()?.takeIf { it.isImagePreview() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        value = withContext(previewDecoder) {
            val bitmap = source?.let { decodePreview(it.bytes, 2048) }
            Preview(bitmap, source.takeIf { bitmap != null })
        }
    }
    val photo = full?.image ?: thumb
    val zoom = remember(file.bytes) { PreviewZoom() }
    val enlarged by remember(zoom) { derivedStateOf { zoom.scale > 1f } }
    val photoName = description?.takeIf { it.isNotBlank() } ?: full?.file?.name ?: file.name
    LiteDialog(onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = dismiss) { Icon(Icons.Rounded.Close, tr(R.string.wb_close_preview), tint = Color.White) }
                Text(full?.file?.name ?: file.name, Modifier.weight(1f), color = Color.White, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                CompositionLocalProvider(LocalContentColor provides Color.White) {
                    ImageActions(full?.let { it.file ?: file }, preview = full != null && full?.file == null)
                }
                IconButton(onClick = { zoom.toggle(photo) }) {
                    Icon(if (enlarged) Icons.Rounded.ZoomOut else Icons.Rounded.ZoomIn,
                        if (enlarged) tr(R.string.wb_zoom_reset) else tr(R.string.wb_zoom_in), tint = Color.White)
                }
            }
            ZoomablePhoto(photoName, photo, zoom, Modifier.fillMaxWidth().weight(1f), dismiss, photoOverlay) {
                if (full != null && full?.image == null) {
                    Row(Modifier.align(Alignment.BottomCenter).background(Color.Black.copy(alpha = .65f))
                        .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(tr(R.string.wb_thumbnail_only), Modifier.weight(1f, fill = false),
                            color = Color.White, style = MaterialTheme.typography.bodySmall)
                        if (original != null) TextButton({ attempt++ }) {
                            Text(tr(R.string.wb_retry), color = Color.White)
                        }
                    }
                }
            }
        }
    }
}

private class PreviewZoom {
    var viewportSize by mutableStateOf(IntSize.Zero)
        private set
    private val viewport get() = viewportSize
    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    private val center get() = Offset(viewport.width / 2f, viewport.height / 2f)

    fun resize(size: IntSize) {
        viewportSize = size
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
