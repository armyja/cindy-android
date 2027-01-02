package dev.armyja.cindylite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.AnswerMedia
import dev.armyja.cindylite.tasks.AnswerNode
import dev.armyja.cindylite.tasks.TaskAttachment
import dev.armyja.cindylite.tasks.answerMediaKinds
import dev.armyja.cindylite.tasks.answerSource
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

private const val MAX_ANNOTATE_MARKS = 64
private const val MAX_BRUSH_POINTS = 512

// Bound simultaneous answer-card media reads so cards cannot saturate RPC or RAM.
private val answerMediaLoadLimiter = Semaphore(2)

internal fun isDynamicMediaSource(raw: Any?): Boolean = raw is JSONObject || raw is JSONArray

/** Identify sources that Lite explicitly refuses to fetch directly (e.g. external web links,
 * local desktop file:// URIs, or mismatched xdt-* schemes). Non-retryable. */
internal fun isUnsupportedExternalSource(kind: String, normalized: String): Boolean {
    val sep = normalized.indexOf("://")
    if (sep <= 0) return false
    return when (normalized.substring(0, sep).lowercase()) {
        "http", "https", "file", "cindy-remote-media", "xdt-file" -> true
        "cindy-media" -> false
        "xdt-image" -> kind != "video" && kind != "audio"
        "xdt-video" -> kind != "video"
        "xdt-audio" -> kind != "audio"
        else -> true
    }
}

/** Respect explicit mobileColumns; for media-only rows/grids, default to columns (or row size up to 3). */
internal fun answerGridColumns(node: AnswerNode): Int {
    val p = node.props
    val mobile = (p.opt("mobileColumns") as? Number)?.toDouble()?.takeIf { it.isFinite() }
    if (mobile != null) return mobile.toInt().coerceIn(1, 3)
    if (node.children.isNotEmpty() && node.children.all { it.kind == "stat" }) return 2
    if (node.children.isNotEmpty() && node.children.all { it.kind in answerMediaKinds }) {
        val columns = (p.opt("columns") as? Number)?.toDouble()?.takeIf { it.isFinite() }
        if (columns != null && columns >= 1.0) return columns.toInt().coerceIn(1, 3)
        if (node.kind == "row" && node.children.size >= 2) return node.children.size.coerceIn(1, 3)
        if (node.kind == "grid" && node.children.size >= 2) return 2
    }
    return 1
}

internal data class AnnotatePoint(val x: Float, val y: Float)

internal data class AnnotateMark(
    val id: String,
    val type: String,
    val x: Float,
    val y: Float,
    val w: Float = 0f,
    val h: Float = 0f,
    val x2: Float = 0f,
    val y2: Float = 0f,
    val points: List<AnnotatePoint> = emptyList()
)

private fun JSONObject.unitFloat(name: String): Float? =
    (opt(name) as? Number)?.toFloat()?.takeIf { it.isFinite() && it in 0f..1f }

private fun sanitizeMarkLabel(raw: Any?): String =
    (raw as? String)?.trim()?.takeIf { it.length in 1..16 && it.none(Char::isISOControl) }.orEmpty()

internal fun parseAnnotateMarks(raw: Any?): List<AnnotateMark> {
    val array = raw as? JSONArray ?: return emptyList()
    return buildList {
        for (i in 0 until minOf(array.length(), MAX_ANNOTATE_MARKS)) {
            val item = array.optJSONObject(i) ?: continue
            val type = (item.opt("type") as? String)?.lowercase() ?: continue
            val label = sanitizeMarkLabel(item.opt("id"))
            val mark = when (type) {
                "point" -> {
                    val x = item.unitFloat("x") ?: continue
                    val y = item.unitFloat("y") ?: continue
                    AnnotateMark(label, type, x, y)
                }
                "box" -> {
                    val x = item.unitFloat("x") ?: continue
                    val y = item.unitFloat("y") ?: continue
                    val w = item.unitFloat("w") ?: continue
                    val h = item.unitFloat("h") ?: continue
                    if (w <= 0f || h <= 0f || x + w > 1f || y + h > 1f) continue
                    AnnotateMark(label, type, x, y, w = w, h = h)
                }
                "arrow" -> {
                    val x = item.unitFloat("x") ?: continue
                    val y = item.unitFloat("y") ?: continue
                    val x2 = item.unitFloat("x2") ?: continue
                    val y2 = item.unitFloat("y2") ?: continue
                    AnnotateMark(label, type, x, y, x2 = x2, y2 = y2)
                }
                "brush" -> {
                    val ptsRaw = item.optJSONArray("points") ?: continue
                    if (ptsRaw.length() == 0) continue
                    val points = ArrayList<AnnotatePoint>(minOf(ptsRaw.length(), MAX_BRUSH_POINTS))
                    var valid = true
                    for (j in 0 until minOf(ptsRaw.length(), MAX_BRUSH_POINTS)) {
                        val parsed = when (val pt = ptsRaw.opt(j)) {
                            is JSONObject -> {
                                val px = pt.unitFloat("x")
                                val py = pt.unitFloat("y")
                                if (px != null && py != null) AnnotatePoint(px, py) else null
                            }
                            is JSONArray -> {
                                if (pt.length() < 2) null else {
                                    val px = (pt.opt(0) as? Number)?.toFloat()?.takeIf { it.isFinite() && it in 0f..1f }
                                    val py = (pt.opt(1) as? Number)?.toFloat()?.takeIf { it.isFinite() && it in 0f..1f }
                                    if (px != null && py != null) AnnotatePoint(px, py) else null
                                }
                            }
                            else -> null
                        }
                        if (parsed == null) {
                            valid = false
                            break
                        }
                        points.add(parsed)
                    }
                    if (!valid || points.isEmpty()) continue
                    AnnotateMark(label, type, points.first().x, points.first().y, points = points)
                }
                else -> continue
            }
            add(mark)
        }
    }
}

internal enum class AnswerImageFailure {
    NONE,
    INVALID_SOURCE,
    EXTERNAL_UNSUPPORTED,
    UNAVAILABLE,
    TOO_LARGE,
    UNSUPPORTED_FORMAT,
    LOAD_FAILED
}

internal fun AnswerImageFailure.canRetry(): Boolean =
    this == AnswerImageFailure.LOAD_FAILED

internal fun AnswerImageFailure.messageRes(): Int = when (this) {
    AnswerImageFailure.INVALID_SOURCE -> R.string.am_invalid_source
    AnswerImageFailure.EXTERNAL_UNSUPPORTED -> R.string.am_external_unsupported
    AnswerImageFailure.UNAVAILABLE -> R.string.am_unavailable
    AnswerImageFailure.TOO_LARGE -> R.string.lite_image_size
    AnswerImageFailure.UNSUPPORTED_FORMAT -> R.string.lite_image_format
    AnswerImageFailure.LOAD_FAILED, AnswerImageFailure.NONE -> R.string.am_load_failed
}

internal fun resolveAnswerMediaFailure(kind: String, normalizedSrc: String?): AnswerImageFailure = when {
    normalizedSrc == null -> AnswerImageFailure.INVALID_SOURCE
    isUnsupportedExternalSource(kind, normalizedSrc) -> AnswerImageFailure.EXTERNAL_UNSUPPORTED
    else -> AnswerImageFailure.NONE
}

private data class AnswerImageResult(
    val file: TaskAttachment? = null,
    val failure: AnswerImageFailure = AnswerImageFailure.NONE
)

internal fun validateLoadedAnswerImage(file: TaskAttachment?): AnswerImageFailure = when {
    file == null -> AnswerImageFailure.LOAD_FAILED
    file.bytes.size !in 1..TaskAttachment.MAX_BYTES -> AnswerImageFailure.TOO_LARGE
    !file.isImagePreview() -> AnswerImageFailure.UNSUPPORTED_FORMAT
    else -> AnswerImageFailure.NONE
}

@Composable
internal fun AnswerMediaNode(
    node: AnswerNode,
    rawSrc: Any?,
    resolvedSrc: Any?,
    alt: String,
    caption: String,
    marks: List<AnnotateMark>,
    isInteractiveAnnotate: Boolean,
    media: AnswerMedia?,
    mediaKey: Any?
) {
    val dynamic = isDynamicMediaSource(rawSrc)
    val src = answerSource(resolvedSrc)
    if (dynamic && src == null) return
    val sourceFailure = resolveAnswerMediaFailure(node.kind, src)
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when (node.kind) {
            "svg" -> AnswerSvg(node, alt)
            "video", "audio" -> {
                if (sourceFailure != AnswerImageFailure.NONE || src == null) {
                    InvalidMediaPlaceholder(node.kind, alt, sourceFailure.messageRes())
                } else {
                    AnswerClip(media, node.id, node.kind, src, alt)
                }
            }
            "image", "annotate" -> {
                val markOverlay: (@Composable BoxScope.() -> Unit)? =
                    if (node.kind == "annotate" && marks.isNotEmpty()) ({ AnnotateMarksOverlay(marks) }) else null
                AnswerImageView(
                    nodeId = node.id,
                    src = src,
                    sourceFailure = sourceFailure,
                    alt = alt,
                    caption = caption,
                    media = media,
                    mediaKey = mediaKey,
                    overlay = markOverlay
                )
                if (node.kind == "annotate" && isInteractiveAnnotate) {
                    Text(
                        tr(R.string.am_annotate_readonly),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant
                    )
                }
            }
        }
        if (caption.isNotBlank()) {
            Text(
                caption,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AnswerImageView(
    nodeId: String,
    src: String?,
    sourceFailure: AnswerImageFailure,
    alt: String,
    caption: String,
    media: AnswerMedia?,
    mediaKey: Any?,
    overlay: (@Composable BoxScope.() -> Unit)?
) {
    val latestMedia by rememberUpdatedState(media)
    var retry by remember(nodeId, src, mediaKey) { mutableIntStateOf(0) }
    var loaded by remember(nodeId, src, mediaKey, retry) { mutableStateOf<AnswerImageResult?>(null) }
    val hasMedia = media != null

    LaunchedEffect(nodeId, src, sourceFailure, mediaKey, hasMedia, retry) {
        if (sourceFailure != AnswerImageFailure.NONE || src == null) {
            loaded = AnswerImageResult(
                failure = if (sourceFailure != AnswerImageFailure.NONE) sourceFailure
                else AnswerImageFailure.INVALID_SOURCE
            )
            return@LaunchedEffect
        }
        val activeMedia = latestMedia
        if (activeMedia == null) {
            loaded = AnswerImageResult(failure = AnswerImageFailure.UNAVAILABLE)
            return@LaunchedEffect
        }
        loaded = null
        loaded = try {
            val file = answerMediaLoadLimiter.withPermit {
                activeMedia.picture(nodeId, src, thumbnail = true)
            }
            val check = validateLoadedAnswerImage(file)
            if (check == AnswerImageFailure.NONE) AnswerImageResult(file = file)
            else AnswerImageResult(failure = check)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            AnswerImageResult(failure = AnswerImageFailure.LOAD_FAILED)
        }
    }

    val a11y = alt.ifBlank { caption }
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val maxHeight = minOf(260.dp, maxWidth * 0.85f).coerceAtLeast(120.dp)
        val placeholderFrame = pictureFrame(null, maxWidth, maxHeight)
        val current = loaded
        val file = current?.file
        if (file != null) {
            val frame = pictureFrame(file.pictureSize, maxWidth, maxHeight)
            Box(Modifier.fillMaxWidth().height(placeholderFrame.height), contentAlignment = Alignment.Center) {
                AttachmentPreview(
                    file = file,
                    frame = frame,
                    original = {
                        val active = latestMedia ?: return@AttachmentPreview null
                        val targetSrc = src ?: return@AttachmentPreview null
                        answerMediaLoadLimiter.withPermit {
                            active.picture(nodeId, targetSrc, thumbnail = false)
                        }?.takeIf { validateLoadedAnswerImage(it) == AnswerImageFailure.NONE }
                    },
                    description = a11y.ifBlank { null },
                    thumbnailOverlay = overlay,
                    photoOverlay = overlay,
                    onRetry = { retry++ }
                )
            }
        } else {
            val failure = current?.failure ?: AnswerImageFailure.NONE
            val canRetry = failure.canRetry()
            val statusText = if (current == null) "" else tr(failure.messageRes())
            Surface(
                onClick = { if (canRetry) retry++ },
                enabled = canRetry,
                shape = RoundedCornerShape(13.dp),
                color = if (current == null) colors.surfaceContainerLow else colors.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(placeholderFrame.height)
                    .semantics {
                        val desc = listOf(a11y, statusText).filter { it.isNotBlank() }.joinToString("，")
                        if (desc.isNotBlank()) contentDescription = desc
                    }
            ) {
                Column(
                    Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        if (current == null) Icons.Rounded.Image else Icons.Rounded.BrokenImage,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                        tint = colors.onSurfaceVariant
                    )
                    if (current != null) {
                        Text(
                            statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (canRetry) {
                            Text(
                                tr(R.string.wb_retry),
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.primary
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InvalidMediaPlaceholder(kind: String, alt: String, reasonRes: Int) {
    val colors = MaterialTheme.colorScheme
    val icon = when (kind) {
        "video" -> Icons.Rounded.Videocam
        "audio" -> Icons.Rounded.Audiotrack
        else -> Icons.Rounded.BrokenImage
    }
    val reason = tr(reasonRes)
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.surfaceContainerHigh,
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                val desc = listOf(alt, reason).filter { it.isNotBlank() }.joinToString("，")
                if (desc.isNotBlank()) contentDescription = desc
            }
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            Text(
                reason,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun BoxScope.AnnotateMarksOverlay(marks: List<AnnotateMark>) {
    val accent = MaterialTheme.colorScheme.primary
    BoxWithConstraints(Modifier.matchParentSize()) {
        val boxW = maxWidth
        val boxH = maxHeight
        Canvas(Modifier.fillMaxSize()) {
            val strokePx = 2.dp.toPx()
            val haloPx = 4.dp.toPx()
            val dotPx = 5.dp.toPx()
            val arrowLen = 10.dp.toPx()
            for (mark in marks) {
                when (mark.type) {
                    "point" -> {
                        val center = Offset(mark.x * size.width, mark.y * size.height)
                        drawCircle(Color.White, radius = dotPx + 1.5.dp.toPx(), center = center)
                        drawCircle(accent, radius = dotPx, center = center)
                    }
                    "box" -> {
                        val tl = Offset(mark.x * size.width, mark.y * size.height)
                        val rect = Size(mark.w * size.width, mark.h * size.height)
                        drawRect(Color.White, tl, rect, style = Stroke(width = haloPx))
                        drawRect(accent, tl, rect, style = Stroke(width = strokePx))
                    }
                    "arrow" -> {
                        val start = Offset(mark.x * size.width, mark.y * size.height)
                        val end = Offset(mark.x2 * size.width, mark.y2 * size.height)
                        drawLine(Color.White, start, end, strokeWidth = haloPx, cap = StrokeCap.Round)
                        drawLine(accent, start, end, strokeWidth = strokePx, cap = StrokeCap.Round)
                        val angle = atan2((end.y - start.y).toDouble(), (end.x - start.x).toDouble())
                        val head1 = Offset(
                            end.x - (arrowLen * cos(angle - 0.5)).toFloat(),
                            end.y - (arrowLen * sin(angle - 0.5)).toFloat()
                        )
                        val head2 = Offset(
                            end.x - (arrowLen * cos(angle + 0.5)).toFloat(),
                            end.y - (arrowLen * sin(angle + 0.5)).toFloat()
                        )
                        drawLine(Color.White, end, head1, strokeWidth = haloPx, cap = StrokeCap.Round)
                        drawLine(Color.White, end, head2, strokeWidth = haloPx, cap = StrokeCap.Round)
                        drawLine(accent, end, head1, strokeWidth = strokePx, cap = StrokeCap.Round)
                        drawLine(accent, end, head2, strokeWidth = strokePx, cap = StrokeCap.Round)
                    }
                    "brush" -> {
                        if (mark.points.size == 1) {
                            val pt = mark.points.first()
                            drawCircle(accent, radius = dotPx * 0.7f, center = Offset(pt.x * size.width, pt.y * size.height))
                        } else {
                            val path = Path().apply {
                                val first = mark.points.first()
                                moveTo(first.x * size.width, first.y * size.height)
                                for (i in 1 until mark.points.size) {
                                    val pt = mark.points[i]
                                    lineTo(pt.x * size.width, pt.y * size.height)
                                }
                            }
                            val join = StrokeJoin.Round
                            drawPath(path, Color.White, style = Stroke(width = haloPx, cap = StrokeCap.Round, join = join))
                            drawPath(path, accent, style = Stroke(width = strokePx, cap = StrokeCap.Round, join = join))
                        }
                    }
                }
            }
        }
        for (mark in marks) {
            if (mark.id.isEmpty()) continue
            val xOffset = (boxW * mark.x).coerceIn(2.dp, (boxW - 26.dp).coerceAtLeast(2.dp))
            val yOffset = (boxH * mark.y).coerceIn(2.dp, (boxH - 20.dp).coerceAtLeast(2.dp))
            Text(
                mark.id,
                color = Color.White,
                fontSize = 10.sp,
                lineHeight = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .offset(x = xOffset, y = yOffset)
                    .background(accent.copy(alpha = 0.9f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp, vertical = 1.dp)
            )
        }
    }
}
