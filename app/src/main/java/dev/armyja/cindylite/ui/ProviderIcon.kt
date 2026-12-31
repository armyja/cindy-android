package dev.armyja.cindylite.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Work
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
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
    val custom = info.pngBase64?.let { encoded ->
        key(encoded) {
            val image by produceState<Bitmap?>(null) {
                value = withContext(Dispatchers.Default) { inlineImage(encoded) }
            }
            image
        }
    }
    val surface = MaterialTheme.colorScheme.surface
    val dark = surface.luminance() < .4f
    val ink = if (dark) Color.White else Color.Black
    val accent = Color.hsl(info.hue.coerceIn(0, 359).toFloat(), .65f, if (dark) .76f else .34f)
    val badge = info.badge > 0
    Box(modifier.size(24.dp)) {
        // Give repeated accounts a separate number without painting over the brand.
        val icon = Modifier.fillMaxSize(if (badge) .72f else 1f)
        when {
            custom != null -> Image(custom.asImageBitmap(), null, icon)
            info.kind == "antigravity" -> AntigravityIcon(icon)
            info.kind == "personal" -> Icon(Icons.Rounded.Person, null, icon, tint = ink)
            info.kind == "work" -> Icon(Icons.Rounded.Work, null, icon, tint = ink)
            else -> {
                val mark = providerMark(info.kind, ink)
                if (mark != null) {
                    Image(painterResource(mark.drawable), null, icon,
                        colorFilter = mark.tint?.let { ColorFilter.tint(it) })
                } else {
                    val first = name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"
                    Monogram(first, accent, surface, icon)
                }
            }
        }
        if (badge) {
            Monogram(if (info.badge > 99) "+" else info.badge.toString(), accent, surface,
                Modifier.align(Alignment.BottomEnd).fillMaxSize(.4f), number = true)
        }
    }
}

// The upstream gradient mesh uses SVG masks and blur. Decode its bundled PNG
// at 160px, independent of display density, instead of upscaling the 640px file.
@Composable
private fun AntigravityIcon(modifier: Modifier) {
    val resources = LocalContext.current.resources
    val bitmap = remember(resources) {
        BitmapFactory.decodeResource(resources, R.drawable.provider_antigravity,
            BitmapFactory.Options().apply { inScaled = false; inSampleSize = 4 })?.asImageBitmap()
    }
    if (bitmap != null) Image(bitmap, null, modifier)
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

private class Mark(val drawable: Int, val tint: Color? = null)

// Fixed local resources only. No path, URL, or resource name comes from the server.
private fun providerMark(kind: String?, ink: Color): Mark? = when (kind) {
    "openai", "openai-spectrum" -> Mark(R.drawable.provider_openai, ink)
    "anthropic" -> Mark(R.drawable.provider_anthropic, ink)
    "pi" -> Mark(R.drawable.provider_pi, ink)
    "google" -> Mark(R.drawable.provider_gemini)
    "deepseek" -> Mark(R.drawable.provider_deepseek)
    "moonshot" -> Mark(R.drawable.provider_kimi, ink)
    "zhipu" -> Mark(R.drawable.provider_zhipu)
    "zai" -> Mark(R.drawable.provider_zai, ink)
    "alibaba" -> Mark(R.drawable.provider_qwen, if (ink == Color.White) ink else null)
    "xai" -> Mark(R.drawable.provider_xai, ink)
    "mistral" -> Mark(R.drawable.provider_mistral)
    "xiaomimimo" -> Mark(R.drawable.provider_xiaomimimo, ink)
    "meta" -> Mark(R.drawable.provider_meta, Color(0xFF0082FB))
    "minimax" -> Mark(R.drawable.provider_minimax)
    "githubcopilot" -> Mark(R.drawable.provider_githubcopilot, ink)
    "github" -> Mark(R.drawable.provider_github, ink)
    "openrouter" -> Mark(R.drawable.provider_openrouter, ink)
    "azure" -> Mark(R.drawable.provider_azure)
    "ollama" -> Mark(R.drawable.provider_ollama, ink)
    "opencode" -> Mark(R.drawable.provider_opencode, ink)
    "huggingface" -> Mark(R.drawable.provider_huggingface)
    "cloudflare" -> Mark(R.drawable.provider_cloudflare)
    "groq" -> Mark(R.drawable.provider_groq, ink)
    "bedrock" -> Mark(R.drawable.provider_bedrock)
    "vercel" -> Mark(R.drawable.provider_vercel, ink)
    "siliconflow" -> Mark(R.drawable.provider_siliconcloud, if (ink == Color.White) ink else null)
    "lmstudio" -> Mark(R.drawable.provider_lmstudio, ink)
    "nvidia" -> Mark(R.drawable.provider_nvidia)
    "together" -> Mark(R.drawable.provider_together)
    "cerebras" -> Mark(R.drawable.provider_cerebras, ink)
    "vllm" -> Mark(R.drawable.provider_vllm)
    "stepfun" -> Mark(R.drawable.provider_stepfun)
    "fireworks" -> Mark(R.drawable.provider_fireworks, if (ink == Color.White) ink else null)
    "volcengine" -> Mark(R.drawable.provider_volcengine)
    "tencentcloud" -> Mark(R.drawable.provider_tencentcloud)
    else -> null
}

@Composable
private fun Monogram(label: String, background: Color, foreground: Color, modifier: Modifier, number: Boolean = false) {
    Box(modifier.drawWithCache {
        val edge = size.minDimension
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            color = foreground.toArgb()
            textAlign = Paint.Align.CENTER
            textSize = edge * if (label.length > 1) .56f else if (number) .78f else .6f
        }
        val baseline = (size.height - paint.ascent() - paint.descent()) / 2
        onDrawBehind {
            if (number) drawCircle(background)
            else drawRoundRect(background, cornerRadius = CornerRadius(edge * .27f))
            drawContext.canvas.nativeCanvas.drawText(label, center.x, baseline, paint)
        }
    })
}
