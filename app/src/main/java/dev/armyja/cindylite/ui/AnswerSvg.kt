package dev.armyja.cindylite.ui

import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import androidx.core.graphics.withSave
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.AnswerNode
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

// Only the protocol's numeric shape language is accepted. No XML, URLs or embedded fonts.
private val separators = Regex("""[\s,]+""")
private val operations = Regex("""(translate|scale|rotate|skewX|skewY|matrix)\(([^()]*)\)\s*""")
private val pathChars = Regex("""[MmZzLlHhVvCcSsQqTtAa0-9.,+eE\s-]+""")
private val numericToken = Regex("""[+-]?(?:\d+\.?\d*|\.\d+)(?:[Ee][+-]?\d+)?""")

private fun Float.valid() = isFinite() && abs(this) <= 100_000f

internal fun vectorNumbers(raw: Any?, limit: Int): List<Float>? {
    val values = when (raw) {
        is JSONArray -> {
            if (raw.length() !in 1..limit) return null
            List(raw.length()) { (raw.opt(it) as? Number)?.toFloat() ?: return null }
        }
        is String -> {
            if (raw.length > 8192) return null
            val list = raw.trim().split(separators, limit + 1)
            if (list.size > limit) return null
            list.map { it.toFloatOrNull() ?: return null }
        }
        else -> return null
    }
    return values.takeIf { it.all { n -> n.valid() } }
}

internal fun vectorBox(raw: Any?): List<Float> =
    vectorNumbers(raw, 4)?.takeIf { it.size == 4 && it[2] >= 1f && it[3] >= 1f }
        ?: listOf(0f, 0f, 640f, 360f)

internal fun safeVectorPath(raw: String): Boolean {
    if (raw.length !in 2..8192 || raw.first() !in "Mm" || !pathChars.matches(raw)) return false
    var count = 0
    for (token in numericToken.findAll(raw)) {
        if (++count > 1536 || token.value.toFloatOrNull()?.valid() != true) return false
    }
    return count >= 2
}

private fun JSONObject.n(key: String, default: Float = 0f) =
    (opt(key) as? Number)?.toFloat()?.takeIf { it.valid() } ?: default

private fun transform(raw: String): Matrix? {
    if (raw.isBlank()) return null
    require(raw.length <= 384)
    val matrix = Matrix()
    var start = 0
    for ((i, match) in operations.findAll(raw).withIndex()) {
        require(i < 8 && start == match.range.first)
        val args = requireNotNull(vectorNumbers(match.groupValues[2], 6))
        val a = args.first()
        when (match.groupValues[1]) {
            "translate" -> matrix.preTranslate(a, args.getOrNull(1) ?: 0f)
            "scale" -> matrix.preScale(a, args.getOrNull(1) ?: a)
            "rotate" -> matrix.preRotate(a, args.getOrNull(1) ?: 0f, args.getOrNull(2) ?: 0f)
            "skewX" -> matrix.preSkew(kotlin.math.tan(Math.toRadians(a.toDouble())).toFloat(), 0f)
            "skewY" -> matrix.preSkew(0f, kotlin.math.tan(Math.toRadians(a.toDouble())).toFloat())
            "matrix" -> matrix.preConcat(Matrix().apply {
                require(args.size == 6)
                setValues(floatArrayOf(a, args[2], args[4], args[1], args[3], args[5], 0f, 0f, 1f))
            })
        }
        start = match.range.last + 1
    }
    require(start == raw.length)
    val values = FloatArray(9)
    matrix.getValues(values)
    require(values.all { it.valid() } && listOf(0, 1, 3, 4).all { abs(values[it]) <= 100f })
    return matrix
}

private fun JSONObject.outline(type: String, x: Float, y: Float): Path? {
    val path = Path()
    when (type) {
        "path" -> {
            val command = (opt("d") as? String)?.trim()?.takeIf(::safeVectorPath) ?: return null
            return PathParser().parsePathString(command).toPath().asAndroidPath()
        }
        "rect" -> {
            val rx = n("rx", n("ry")).coerceAtLeast(0f)
            val ry = n("ry", rx).coerceAtLeast(0f)
            if (n("width") <= 0 || n("height") <= 0) return null
            path.addRoundRect(x, y, x + n("width"), y + n("height"), rx, ry, Path.Direction.CW)
        }
        "circle", "ellipse" -> {
            val cx = n("cx")
            val cy = n("cy")
            val rx = n("rx", n("r"))
            val ry = n("ry", n("r"))
            if (rx <= 0 || ry <= 0) return null
            path.addOval(cx - rx, cy - ry, cx + rx, cy + ry, Path.Direction.CW)
        }
        "line" -> {
            path.moveTo(n("x1"), n("y1"))
            path.lineTo(n("x2"), n("y2"))
        }
        "polyline", "polygon" -> {
            val points = vectorNumbers(opt("points"), 1536) ?: return null
            if (points.size < 4 || points.size % 2 != 0) return null
            path.moveTo(points[0], points[1])
            for (i in 2 until points.size step 2) path.lineTo(points[i], points[i + 1])
            if (type == "polygon") path.close()
        }
        else -> return null
    }
    return path
}

private class VectorShape(
    val path: Path?, val text: String?, val x: Float, val y: Float, val matrix: Matrix?,
    val paints: List<Paint>
)

private fun JSONObject.shape(inks: Map<String, Int>): VectorShape? {
    val type = opt("type") as? String ?: return null
    val x = n("x")
    val y = n("y")
    val text = if (type == "text") when (val value = opt("text")) {
        is String, is Number, is Boolean -> value.toString().take(1024)
        else -> return null
    } else null
    val path = if (text == null) outline(type, x, y) ?: return null else null
    val paints = listOf("fill", "stroke").mapNotNull { layer ->
        val stroke = layer == "stroke"
        val role = opt(layer) as? String ?: if (stroke || type == "line") return@mapNotNull null else "primary"
        val ink = inks[role] ?: return@mapNotNull null
        val opacity = n("opacity", 1f).coerceIn(0f, 1f) * n(layer + "Opacity", 1f).coerceIn(0f, 1f)
        if (opacity <= 0 || stroke && n("strokeWidth", 1f) <= 0) return@mapNotNull null
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ink
            alpha = (alpha * opacity).toInt()
            if (stroke) {
                style = Paint.Style.STROKE
                strokeWidth = n("strokeWidth", 1f).coerceIn(.1f, 256f)
                strokeCap = when (opt("strokeLinecap")) {
                    "round" -> Paint.Cap.ROUND
                    "square" -> Paint.Cap.SQUARE
                    else -> Paint.Cap.BUTT
                }
                strokeJoin = when (opt("strokeLinejoin")) {
                    "round" -> Paint.Join.ROUND
                    "bevel" -> Paint.Join.BEVEL
                    else -> Paint.Join.MITER
                }
                val dash = vectorNumbers(opt("strokeDasharray"), 16)
                if (dash != null && dash.size >= 2 && dash.size % 2 == 0 && dash.all { it >= 1f }) {
                    pathEffect = DashPathEffect(dash.toFloatArray(), 0f)
                }
            }
            if (text != null) {
                textSize = n("fontSize", 14f).coerceIn(1f, 512f)
                letterSpacing = (n("letterSpacing") / textSize).coerceIn(-1f, 4f)
                val weight = opt("fontWeight")?.toString()
                isFakeBoldText = weight == "bold" || (weight?.toIntOrNull() ?: 0) >= 600
                textAlign = when (opt("textAnchor")) {
                    "middle" -> Paint.Align.CENTER
                    "end" -> Paint.Align.RIGHT
                    else -> Paint.Align.LEFT
                }
            }
        }
    }
    if (paints.isEmpty()) return null
    return VectorShape(path, text, x, y, transform((opt("transform") as? String).orEmpty().trim()), paints)
}

@Composable
internal fun AnswerSvg(node: AnswerNode, alt: String) {
    val colors = MaterialTheme.colorScheme
    val box = remember(node.props) { vectorBox(node.props.opt("viewBox")) }
    val inks = remember(colors) {
        mapOf("primary" to colors.primary.toArgb(), "secondary" to colors.onSurfaceVariant.toArgb(),
            "tertiary" to colors.tertiary.toArgb(), "success" to colors.primary.toArgb(),
            "warning" to colors.tertiary.toArgb(), "danger" to colors.error.toArgb())
    }
    var shapes by remember(node.props, inks) { mutableStateOf<List<VectorShape>?>(null) }
    LaunchedEffect(node.props, inks) {
        shapes = withContext(Dispatchers.Default) {
            val rows = node.props.optJSONArray("shapes")
            List(minOf(rows?.length() ?: 0, 512)) { i ->
                // A malformed path must not take down its neighbours or the conversation.
                try { rows?.optJSONObject(i)?.shape(inks) } catch (_: RuntimeException) { null }
            }.filterNotNull()
        }
    }
    val label = alt.ifBlank { tr(R.string.card_drawing) }
    val current = shapes
    if (current != null && current.isEmpty()) {
        Text(alt.ifBlank { tr(R.string.card_drawing_invalid) }, style = MaterialTheme.typography.bodyMedium)
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val height = (maxWidth * (box[3] / box[2])).coerceIn(32.dp, 480.dp)
        Canvas(Modifier.fillMaxWidth().height(height).semantics { contentDescription = label }) {
            val scale = minOf(size.width / box[2], size.height / box[3])
            val canvas = drawContext.canvas.nativeCanvas
            canvas.withSave {
                canvas.clipRect(0f, 0f, size.width, size.height)
                canvas.translate((size.width - box[2] * scale) / 2, (size.height - box[3] * scale) / 2)
                canvas.scale(scale, scale)
                canvas.translate(-box[0], -box[1])
                for (shape in current.orEmpty()) {
                    canvas.withSave {
                        shape.matrix?.let { canvas.concat(it) }
                        for (paint in shape.paints) {
                            if (shape.path != null) canvas.drawPath(shape.path, paint)
                            else if (shape.text != null) canvas.drawText(shape.text, shape.x, shape.y, paint)
                        }
                    }
                }
            }
        }
    }
}
