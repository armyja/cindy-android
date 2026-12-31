package dev.armyja.cindylite.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Picture
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.ModelOption
import dev.armyja.cindylite.tasks.ProviderIconInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Base64

@Composable
internal fun ProviderIcon(option: ModelOption, modifier: Modifier = Modifier) {
    ProviderIcon(option.providerIcon, option.providerName, modifier)
}

@Composable
internal fun ProviderIcon(info: ProviderIconInfo, name: String, modifier: Modifier = Modifier) {
    val encoded = info.pngBase64
    val custom = if (encoded != null) key(encoded) {
        val image by produceState<Bitmap?>(null) {
            value = withContext(Dispatchers.Default) { inlineImage(encoded) }
        }
        image
    } else null
    val colors = MaterialTheme.colorScheme
    val ink = colors.onSurface.toArgb()
    val surface = colors.surface.toArgb()
    val dark = colors.surface.luminance() < 0.4f
    val accent = Color.hsl(info.hue.coerceIn(0, 359).toFloat(), .65f, if (dark) .76f else .34f).toArgb()
    Box(modifier.size(24.dp).drawWithCache {
        // Record the vector geometry once per icon. No path parsing while scrolling the picker.
        val picture = Picture()
        val canvas = picture.beginRecording(24, 24)
        val mark = ProviderMark(canvas, ink, surface, accent)
        if (custom != null) {
            canvas.drawBitmap(custom, null, RectF(0f, 0f, 24f, 24f), Paint(Paint.FILTER_BITMAP_FLAG))
        } else mark.draw(info.kind, name)
        if (info.badge > 0) mark.badge(info.badge)
        picture.endRecording()
        val radius = size.minDimension / 2
        val destination = RectF(size.width / 2 - radius, size.height / 2 - radius,
            size.width / 2 + radius, size.height / 2 + radius)
        onDrawBehind { drawContext.canvas.nativeCanvas.drawPicture(picture, destination) }
    })
}

private fun inlineImage(encoded: String): Bitmap? {
    if (encoded.length !in 1..16_384) return null
    return try {
        val bytes = Base64.getDecoder().decode(encoded)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outMimeType != "image/png" || bounds.outWidth != 48 || bounds.outHeight != 48) return null
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (_: RuntimeException) {
        null
    }
}

/** Small, locally drawn identifiers on a 24-unit grid. Only fixed paths below are parsed. */
private class ProviderMark(
    val canvas: Canvas, val ink: Int, val surface: Int, val accent: Int
) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private fun solid(color: Int): Paint = paint.apply {
        shader = null
        style = Paint.Style.FILL
        this.color = color
    }

    private fun shape(data: String, color: Int = ink, width: Float = 0f, gradient: Shader? = null) {
        val path = PathParser().parsePathString(data).toPath().asAndroidPath()
        path.fillType = Path.FillType.EVEN_ODD
        solid(color).apply {
            shader = gradient
            if (width > 0) {
                style = Paint.Style.STROKE
                strokeWidth = width
            }
        }
        canvas.drawPath(path, paint)
    }

    private fun gradient(vararg colors: Long, diagonal: Boolean = false) = LinearGradient(
        1f, if (diagonal) 22f else 12f, 23f, if (diagonal) 2f else 12f,
        colors.map { it.toInt() }.toIntArray(), null, Shader.TileMode.CLAMP)

    private fun text(label: String, center: Float, size: Float, color: Int) {
        solid(color).apply {
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
            textSize = size
            isSubpixelText = true
            isLinearText = true
        }
        canvas.drawText(label, center, center - (paint.ascent() + paint.descent()) / 2, paint)
    }

    fun badge(number: Int) {
        canvas.drawCircle(18.4f, 18.4f, 6.3f, solid(surface))
        canvas.drawCircle(18.4f, 18.4f, 5.4f, solid(accent))
        text(if (number > 99) "+" else number.toString(), 18.4f, if (number < 10) 8.9f else 7.4f, surface)
    }

    fun draw(kind: String?, name: String) {
        when (kind) {
            "openai", "openai-spectrum" -> {
                // Each arm continues one side of the central hexagon into a circular lobe.
                val spectrum = intArrayOf(0xff687efd.toInt(), 0xff18afcf.toInt(), 0xff29bf88.toInt(),
                    0xffeea034.toInt(), 0xfff15767.toInt(), 0xffad69f2.toInt())
                canvas.save()
                repeat(6) { index ->
                    shape("M8.5 14 V7.86 L13.94 4.72 C16.02 3.51 18.69 3.85 20.39 5.56 " +
                        "C22.1 7.27 22.43 9.91 21.22 12",
                        if (kind == "openai") ink else spectrum[index], 1.75f)
                    canvas.rotate(60f, 12f, 12f)
                }
                canvas.restore()
            }
            "google" -> shape("M12 0.6 C13.3 7.7 16.3 10.7 23.4 12 " +
                "C16.3 13.3 13.3 16.3 12 23.4 C10.7 16.3 7.7 13.3 0.6 12 C7.7 10.7 10.7 7.7 12 0.6Z",
                gradient = gradient(0xff16b191, 0xff3484ff, 0xff746bfa, 0xffff677b, diagonal = true))
            "antigravity" -> shape("M0.7 19.7 C4.5 17.5 6.4 10.9 8.6 5.5 " +
                "C10 2 14 2 15.4 5.5 C17.8 11.4 19.4 17.3 23.3 19.7 " +
                "C18.1 21.6 15.1 16.4 12 10.1 C9.2 16.1 6.2 21.6 0.7 19.7Z",
                gradient = gradient(0xff518eff, 0xff2878ff, 0xff9e70fe, 0xfffa594d, 0xffffb622, 0xff15b67f))
            "anthropic" -> shape("M1 20 L7.5 4 H11 L17.45 20 H13.8 L12.5 16.6 H6 L4.7 20Z " +
                "M7.15 13.6 H11.35 L9.27 8.1Z M13.2 4 H16.8 L23.3 20 H19.6Z")
            "github" -> {
                canvas.drawCircle(12f, 12f, 11f, solid(ink))
                shape("M8.5 23 V20 Q4.8 20.5 4.3 17.8 Q4 16.8 3.2 16.5 Q4.3 16 5.3 17.3 " +
                    "Q6.3 19 8.6 18.3 Q8.9 17 9.5 16.7 C4.6 16.3 3 11.7 5.9 8 " +
                    "Q5.1 6.3 5.9 4.4 Q7.5 4.4 9.3 5.7 Q12 5 14.7 5.7 Q16.6 4.4 18.1 4.4 " +
                    "Q18.9 6.3 18.1 8 C21 11.7 19.4 16.3 14.5 16.7 Q15.7 17.5 15.5 20 V23Z", surface)
            }
            "githubcopilot" -> {
                shape("M3 11 V8 C3 0.8 21 0.8 21 8 V11 Q23 11 23 14 V17 H21 " +
                    "Q12 26 3 17 H1 V14 Q1 11 3 11Z")
                shape("M4.5 8 Q4.6 4.5 10.5 4.7 L10.8 8.5 Q10.6 11 5.5 10.8Z " +
                    "M19.5 8 Q19.4 4.5 13.5 4.7 L13.2 8.5 Q13.4 11 18.5 10.8Z " +
                    "M5 12 Q12 14 19 12 V16.5 Q12 22.7 5 16.5Z", surface)
                shape("M9 14.9 V16.9 M15 14.9 V16.9", width = 1.8f)
            }
            "openrouter" -> {
                shape("M2 12 H6 C12 12 12 6 18 6 M6 12 C12 12 12 18 18 18", width = 2.8f)
                shape("M16 1.5 L23 6 L16 10.5Z M16 13.5 L23 18 L16 22.5Z")
            }
            "deepseek" -> {
                shape("M1 10 Q3 8 7 10 C12 4 15 15 19 10 Q16 7 19 3.5 L20.5 7 L23 5 " +
                    "Q24 10 20.7 12 C18.8 22 6.2 22 1 10Z", 0xff4586ff.toInt())
                shape("M6.1 13.3 Q10 17.1 15.7 17 Q9 19.6 6.1 13.3Z", surface)
                canvas.drawCircle(8f, 11f, .85f, solid(surface))
            }
            "xai" -> shape("M2 5 H6.2 L19 22 H14.9Z M2 22 L8.5 13.7 L10.4 16.2 L6 22Z " +
                "M10.4 9.7 L18.8 1.6 L12.2 12Z M19.4 6 H22 V22 H19.4Z")
            "moonshot" -> {
                shape("M3 3 H7.2 V11 L15.1 3 H20 L11.7 11.8 L21 21 H15.4 L7.2 13 V21 H3Z")
                canvas.drawCircle(19.8f, 10f, 2.5f, solid(0xff4e78fa.toInt()))
            }
            "zhipu", "zai" -> shape("M2 4 H22 L18 8 H2Z M3 16 L10 9 H16 L9 16Z M2 21 L6 17 H22 V21Z",
                if (kind == "zhipu") 0xff5487ff.toInt() else ink)
            "alibaba" -> {
                canvas.save()
                repeat(3) {
                    shape("M12 12 L7 4 H17 L21 11 H16 L14.2 7.8 H12.5 L15 12Z", 0xff8e74ff.toInt())
                    canvas.rotate(120f, 12f, 12f)
                }
                canvas.restore()
            }
            "meta" -> shape("M12 12 C8 5 6 4 3.7 9 C0 17 4.5 23 10.5 14 " +
                "C16 5 18 4 20.3 9 C24 17 19.5 23 13.5 14Z", 0xff398bfd.toInt(), 2.7f)
            "mistral" -> {
                val bands = intArrayOf(0xffffdb3e.toInt(), 0xffffb320.toInt(), 0xffff8215.toInt(),
                    0xfffe571c.toInt(), 0xffed351c.toInt())
                listOf("10001", "11011", "10101", "10001", "10001").forEachIndexed { y, row ->
                    row.forEachIndexed { x, pixel ->
                        if (pixel == '1') canvas.drawRect(2f + 4*x, 2f + 4*y, 6f + 4*x, 6f + 4*y, solid(bands[y]))
                    }
                }
            }
            "azure" -> shape("M8 2 H16 L23 22 H16 L9 16 H16 L12 5 L6 22 H1Z",
                gradient = gradient(0xff159cfa, 0xff1863ce))
            "vercel" -> shape("M12 2 L23.5 21 H0.5Z")
            "pi" -> text("π", 12f, 23f, ink)
            "personal" -> {
                canvas.drawCircle(12f, 7f, 4.7f, solid(ink))
                shape("M2.5 21 Q3.5 13 12 13 Q20.5 13 21.5 21Z")
            }
            "work" -> shape("M2 7 H22 V20 H2Z M8 7 V4 H16 V7 M2 12 H22 M12 11 V14", width = 2f)
            else -> {
                canvas.drawRoundRect(1f, 1f, 23f, 23f, 6.5f, 6.5f, solid(accent))
                val first = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"
                text(first, 12f, if (first.length == 1) 13.5f else 10f, surface)
            }
        }
    }
}
