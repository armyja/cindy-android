package dev.armyja.cindylite.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.core.graphics.withRotation
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.Random

internal const val BUDDY_PORTRAIT_MAX_BASE64 = 55_000
internal const val BUDDY_PORTRAIT_SIZE = 256
internal const val BUDDY_PORTRAIT_MAX_DIMENSION = 20_000
private const val BUDDY_PORTRAIT_DECODE_MAX = 1024
private const val BUDDY_PORTRAIT_MAX_INPUT_BYTES = 24 * 1024 * 1024
private val portraitBase64 = Regex("[A-Za-z0-9+/]+={0,2}")

internal data class BuddyPortraitDimensions(val width: Int, val height: Int, val mime: String)

internal data class BuddyPortraitCrop(val left: Int, val top: Int, val side: Int)

internal data class BuddyPortraitCircle(
    val x: Float, val y: Float, val radius: Float, val color: Int, val alpha: Int
)

internal data class BuddyPortraitRing(
    val x: Float, val y: Float, val outerRadius: Float, val innerRadius: Float,
    val color: Int, val alpha: Int
)

/** Pure native drawing parameters; Android Canvas rendering consumes this without losing testability. */
internal data class BuddyPortraitArt(
    val width: Int,
    val height: Int,
    val backgroundTop: Int,
    val backgroundBottom: Int,
    val mainCircle: BuddyPortraitCircle,
    val secondCircle: BuddyPortraitCircle,
    val ring: BuddyPortraitRing,
    val bandAngle: Float,
    val bandHalfWidth: Float,
    val bandAlpha: Int,
    val dots: List<BuddyPortraitCircle>
)

/** Deterministic compression policy. The final 48px step keeps even worst-case output tiny. */
internal data class BuddyPortraitCompression(val size: Int, val quality: Int)

internal val BUDDY_PORTRAIT_COMPRESSION_STEPS = listOf(
    BuddyPortraitCompression(256, 85),
    BuddyPortraitCompression(192, 70),
    BuddyPortraitCompression(128, 55),
    BuddyPortraitCompression(96, 45),
    BuddyPortraitCompression(64, 35),
    BuddyPortraitCompression(48, 30)
)

internal fun buddyPortraitRawBudgetBase64(size: Int): Int {
    val bytes = size.coerceAtLeast(1).let { it * it * 3 + 4096 }
    return ((bytes + 2) / 3) * 4
}

internal fun buddyPortraitSampleSize(
    width: Int,
    height: Int,
    maxDimension: Int = BUDDY_PORTRAIT_DECODE_MAX
): Int {
    if (width <= 0 || height <= 0 || maxDimension <= 0) return 1
    val largest = maxOf(width, height)
    var sample = 1
    while (largest / sample > maxDimension && sample <= 1 shl 29) sample = sample shl 1
    return sample
}

internal fun buddyPortraitCrop(width: Int, height: Int): BuddyPortraitCrop? {
    if (width <= 0 || height <= 0) return null
    val side = minOf(width, height)
    return BuddyPortraitCrop((width - side) / 2, (height - side) / 2, side)
}

private fun hsvColor(hue: Int, saturation: Float, value: Float): Int {
    val h = (((hue % 360) + 360) % 360) / 60f
    val c = value * saturation.coerceIn(0f, 1f)
    val x = c * (1f - kotlin.math.abs(h % 2f - 1f))
    val m = value.coerceIn(0f, 1f) - c
    val (r, g, b) = when (h.toInt().coerceIn(0, 5)) {
        0 -> Triple(c, x, 0f)
        1 -> Triple(x, c, 0f)
        2 -> Triple(0f, c, x)
        3 -> Triple(0f, x, c)
        4 -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return (0xFF shl 24) or
        (((r + m) * 255f).toInt().coerceIn(0, 255) shl 16) or
        (((g + m) * 255f).toInt().coerceIn(0, 255) shl 8) or
        (((b + m) * 255f).toInt().coerceIn(0, 255))
}

/** Pure random palette/geometry description; all coordinates are normalized to the canvas. */
internal fun buddyPortraitArt(seed: Long, size: Int = BUDDY_PORTRAIT_SIZE): BuddyPortraitArt {
    val random = Random(seed)
    val baseHue = random.nextInt(360)
    val top = hsvColor(baseHue, 0.55f + random.nextFloat() * 0.12f, 0.94f)
    val bottom = hsvColor((baseHue + 18 + random.nextInt(30)) % 360, 0.56f + random.nextFloat() * 0.12f, 0.74f)
    val accent = hsvColor((baseHue + 140 + random.nextInt(50)) % 360, 0.58f + random.nextFloat() * 0.14f, 0.98f)
    val accent2 = hsvColor((baseHue + 35 + random.nextInt(35)) % 360, 0.42f + random.nextFloat() * 0.12f, 1f)
    val ringOuter = 0.20f + random.nextFloat() * 0.10f
    val ringInner = ringOuter * (0.66f + random.nextFloat() * 0.10f)
    val dots = buildList {
        repeat(3 + random.nextInt(3)) {
            add(BuddyPortraitCircle(
                x = 0.10f + random.nextFloat() * 0.80f,
                y = 0.12f + random.nextFloat() * 0.76f,
                radius = 0.018f + random.nextFloat() * 0.025f,
                color = accent2,
                alpha = 200
            ))
        }
    }
    return BuddyPortraitArt(
        width = size,
        height = size,
        backgroundTop = top,
        backgroundBottom = bottom,
        mainCircle = BuddyPortraitCircle(
            x = 0.52f + random.nextFloat() * 0.34f,
            y = 0.18f + random.nextFloat() * 0.26f,
            radius = 0.23f + random.nextFloat() * 0.12f,
            color = accent,
            alpha = 184
        ),
        secondCircle = BuddyPortraitCircle(
            x = 0.10f + random.nextFloat() * 0.26f,
            y = 0.56f + random.nextFloat() * 0.26f,
            radius = 0.16f + random.nextFloat() * 0.11f,
            color = accent2,
            alpha = 148
        ),
        ring = BuddyPortraitRing(
            x = 0.20f + random.nextFloat() * 0.60f,
            y = 0.22f + random.nextFloat() * 0.56f,
            outerRadius = ringOuter,
            innerRadius = ringInner,
            color = accent2,
            alpha = 107
        ),
        bandAngle = -40f + random.nextFloat() * 80f,
        bandHalfWidth = 0.055f + random.nextFloat() * 0.035f,
        bandAlpha = 51,
        dots = dots
    )
}

private fun decodePortraitBytes(encoded: String): ByteArray? {
    if (encoded.length !in 1..BUDDY_PORTRAIT_MAX_BASE64 || encoded.length % 4 != 0 ||
        !portraitBase64.matches(encoded)) return null
    return try {
        Base64.getDecoder().decode(encoded).takeIf { it.isNotEmpty() }
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun readUnsignedShort(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

private fun readInt(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)

private fun pngDimensions(bytes: ByteArray): BuddyPortraitDimensions? {
    val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    if (bytes.size < 33 || signature.indices.any { bytes[it] != signature[it] }) return null
    if (readInt(bytes, 8) != 13 || bytes[12] != 0x49.toByte() || bytes[13] != 0x48.toByte() ||
        bytes[14] != 0x44.toByte() || bytes[15] != 0x52.toByte()) return null
    val width = readInt(bytes, 16)
    val height = readInt(bytes, 20)
    if (width !in 1..BUDDY_PORTRAIT_MAX_DIMENSION || height !in 1..BUDDY_PORTRAIT_MAX_DIMENSION) return null
    val bitDepth = bytes[24].toInt() and 0xFF
    val colorType = bytes[25].toInt() and 0xFF
    val compression = bytes[26].toInt() and 0xFF
    val filter = bytes[27].toInt() and 0xFF
    val interlace = bytes[28].toInt() and 0xFF
    val allowedDepths = when (colorType) {
        0 -> setOf(1, 2, 4, 8, 16)
        2 -> setOf(8, 16)
        3 -> setOf(1, 2, 4, 8)
        4, 6 -> setOf(8, 16)
        else -> return null
    }
    if (bitDepth !in allowedDepths ||
        compression != 0 || filter != 0 || interlace !in setOf(0, 1)) return null
    val iend = bytes.size - 12
    if (readInt(bytes, iend) != 0 || bytes[iend + 4] != 0x49.toByte() ||
        bytes[iend + 5] != 0x45.toByte() || bytes[iend + 6] != 0x4E.toByte() ||
        bytes[iend + 7] != 0x44.toByte()) return null
    return BuddyPortraitDimensions(width, height, "image/png")
}

private fun jpegDimensions(bytes: ByteArray): BuddyPortraitDimensions? {
    if (bytes.size < 8 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return null
    if (bytes[bytes.size - 2] != 0xFF.toByte() || bytes[bytes.size - 1] != 0xD9.toByte()) return null
    var offset = 2
    var dims: Pair<Int, Int>? = null
    var sawStartOfScan = false
    while (offset + 1 < bytes.size) {
        if (bytes[offset] != 0xFF.toByte()) return null
        while (offset < bytes.size && bytes[offset] == 0xFF.toByte()) offset++
        if (offset >= bytes.size) break
        val marker = bytes[offset].toInt() and 0xFF
        offset++
        if (marker == 0xD9) break
        if (marker == 0x01 || marker in 0xD0..0xD7) continue
        if (marker == 0xDA) {
            sawStartOfScan = true
            break
        }
        if (offset + 2 > bytes.size) return null
        val length = readUnsignedShort(bytes, offset)
        if (length < 2 || offset + length > bytes.size) return null
        val isSof = marker in setOf(
            0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
            0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF
        )
        if (isSof) {
            if (length < 7) return null
            val height = readUnsignedShort(bytes, offset + 3)
            val width = readUnsignedShort(bytes, offset + 5)
            if (width !in 1..BUDDY_PORTRAIT_MAX_DIMENSION ||
                height !in 1..BUDDY_PORTRAIT_MAX_DIMENSION) return null
            dims = width to height
        }
        offset += length
    }
    val size = dims ?: return null
    if (!sawStartOfScan) return null
    return BuddyPortraitDimensions(size.first, size.second, "image/jpeg")
}

/** Structural PNG/JPEG dimensions check; rejects magic-byte stubs and malformed dimensions. */
internal fun buddyPortraitDimensions(bytes: ByteArray): BuddyPortraitDimensions? =
    pngDimensions(bytes) ?: jpegDimensions(bytes)

/** A pure base64 JPEG/PNG within the protocol size limit, with real header/dimension structure. */
internal fun validBuddyPortrait(value: String): Boolean {
    val bytes = decodePortraitBytes(value) ?: return false
    if (bytes.size > BUDDY_PORTRAIT_MAX_BASE64 * 3 / 4) return false
    return buddyPortraitDimensions(bytes) != null
}

private fun renderBuddyPortrait(art: BuddyPortraitArt): Bitmap {
    val width = art.width.coerceAtLeast(1)
    val height = art.height.coerceAtLeast(1)
    val bitmap = createBitmap(width, height)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    paint.shader = LinearGradient(
        0f, 0f, width * 0.35f, height.toFloat(),
        art.backgroundTop, art.backgroundBottom, Shader.TileMode.CLAMP
    )
    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    paint.shader = null
    paint.style = Paint.Style.FILL
    fun circle(spec: BuddyPortraitCircle) {
        paint.color = spec.color
        paint.alpha = spec.alpha.coerceIn(0, 255)
        canvas.drawCircle(spec.x * width, spec.y * height, spec.radius * width, paint)
    }
    circle(art.mainCircle)
    circle(art.secondCircle)
    val ring = art.ring
    paint.color = ring.color
    paint.alpha = ring.alpha.coerceIn(0, 255)
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = ((ring.outerRadius - ring.innerRadius) * width).coerceAtLeast(1f)
    canvas.drawCircle(
        ring.x * width, ring.y * height,
        ((ring.outerRadius + ring.innerRadius) * 0.5f * width).coerceAtLeast(1f), paint
    )
    paint.style = Paint.Style.FILL
    paint.color = 0xFFFFFFFF.toInt()
    paint.alpha = art.bandAlpha.coerceIn(0, 255)
    canvas.withRotation(art.bandAngle, width * 0.5f, height * 0.5f) {
        drawRect(
            -width.toFloat(), height * 0.5f - art.bandHalfWidth * width,
            width * 2f, height * 0.5f + art.bandHalfWidth * width, paint
        )
    }
    for (dot in art.dots) circle(dot)
    return bitmap
}

/**
 * Deterministic ordered fallback. A 48px JPEG plus protocol headers is safely below the
 * 55,000 character ceiling even when compression gives little gain, so generation never
 * relies on picking a lucky random seed.
 */
private fun compressBuddyPortrait(bitmap: Bitmap): String {
    for (step in BUDDY_PORTRAIT_COMPRESSION_STEPS) {
        val scaled = if (bitmap.width == step.size && bitmap.height == step.size) bitmap
            else bitmap.scale(step.size, step.size)
        try {
            val output = ByteArrayOutputStream()
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, step.quality, output)) continue
            val encoded = Base64.getEncoder().encodeToString(output.toByteArray())
            if (encoded.length <= BUDDY_PORTRAIT_MAX_BASE64 && validBuddyPortrait(encoded)) return encoded
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }
    throw IOException(tr(R.string.buddy_portrait_failed))
}

/** Render a fresh native Canvas portrait on a background dispatcher and compress it once. */
internal suspend fun randomBuddyPortrait(): String = withContext(Dispatchers.Default) {
    val art = buddyPortraitArt(Random().nextLong())
    val bitmap = renderBuddyPortrait(art)
    try {
        compressBuddyPortrait(bitmap)
    } finally {
        if (!bitmap.isRecycled) bitmap.recycle()
    }
}

private fun decodeBuddyPortraitBitmap(encoded: String): Bitmap? {
    if (!validBuddyPortrait(encoded)) return null
    val bytes = decodePortraitBytes(encoded) ?: return null
    val expected = buddyPortraitDimensions(bytes) ?: return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth != expected.width || bounds.outHeight != expected.height ||
        bounds.outWidth !in 1..BUDDY_PORTRAIT_MAX_DIMENSION ||
        bounds.outHeight !in 1..BUDDY_PORTRAIT_MAX_DIMENSION ||
        bounds.outMimeType !in setOf("image/jpeg", "image/png")) return null
    val options = BitmapFactory.Options().apply {
        inSampleSize = buddyPortraitSampleSize(bounds.outWidth, bounds.outHeight)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    if (bitmap.width !in 1..BUDDY_PORTRAIT_DECODE_MAX ||
        bitmap.height !in 1..BUDDY_PORTRAIT_DECODE_MAX) {
        bitmap.recycle()
        return null
    }
    return bitmap
}

private fun rotatePortraitBitmap(bitmap: Bitmap, orientation: Int): Bitmap {
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            matrix.setRotate(90f); matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            matrix.setRotate(270f); matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
        else -> return bitmap
    }
    val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (rotated !== bitmap) bitmap.recycle()
    return rotated
}

private fun centerCropPortrait(bitmap: Bitmap): Bitmap {
    val crop = buddyPortraitCrop(bitmap.width, bitmap.height) ?: throw IOException()
    if (bitmap.width == bitmap.height) return bitmap
    return Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.side, crop.side)
}

private fun copyPickedPortrait(context: Context, uri: Uri, target: File) {
    val input = context.contentResolver.openInputStream(uri) ?: throw IOException()
    input.use { stream ->
        target.outputStream().use { output ->
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
                if (total > BUDDY_PORTRAIT_MAX_INPUT_BYTES) throw IOException()
                output.write(buffer, 0, count)
            }
        }
    }
}

/** Read once into a private temp file, downscale/crop/compress, and always remove the temp file. */
private suspend fun pickedBuddyPortrait(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    val temp = File.createTempFile("buddy-portrait-", ".img", context.cacheDir)
    try {
        copyPickedPortrait(context, uri, temp)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(temp.absolutePath, bounds)
        if (bounds.outWidth !in 1..BUDDY_PORTRAIT_MAX_DIMENSION ||
            bounds.outHeight !in 1..BUDDY_PORTRAIT_MAX_DIMENSION ||
            bounds.outMimeType?.startsWith("image/") != true) throw IOException()
        val options = BitmapFactory.Options().apply {
            inSampleSize = buddyPortraitSampleSize(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bitmap = BitmapFactory.decodeFile(temp.absolutePath, options) ?: throw IOException()
        val orientation = try {
            ExifInterface(temp.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        bitmap = rotatePortraitBitmap(bitmap, orientation)
        val square = centerCropPortrait(bitmap)
        if (square !== bitmap) bitmap.recycle()
        try {
            compressBuddyPortrait(square)
        } finally {
            if (!square.isRecycled) square.recycle()
        }
    } finally {
        temp.delete()
    }
}

/** Native avatar input: random Canvas avatar or a bounded square photo upload. */
@Composable
internal fun BuddyPortraitField(value: String, enabled: Boolean, onChange: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestEnabled by rememberUpdatedState(enabled)
    val latestChange by rememberUpdatedState(onChange)
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val encoded = value
    val preview by produceState<ImageBitmap?>(initialValue = null, encoded) {
        this.value = if (encoded.isBlank()) null else {
            val decoded = withContext(Dispatchers.Default) { decodeBuddyPortraitBitmap(encoded) }
            decoded?.asImageBitmap()
        }
    }
    fun start(work: suspend () -> String?) {
        if (busy || !enabled) return
        scope.launch {
            busy = true
            failed = false
            try {
                val next = work()
                currentCoroutineContext().ensureActive()
                if (next != null && latestEnabled) latestChange(next) else if (next == null) failed = true
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (currentCoroutineContext().isActive) failed = true
            } finally {
                busy = false
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) start { pickedBuddyPortrait(context, uri) }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                Modifier.size(72.dp).clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center
            ) {
                val image = preview
                if (image != null) {
                    Image(
                        bitmap = image,
                        contentDescription = tr(R.string.buddy_portrait_preview),
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop
                    )
                } else {
                    Icon(
                        Icons.Rounded.Person,
                        contentDescription = tr(R.string.buddy_portrait_preview),
                        modifier = Modifier.size(34.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = { start { randomBuddyPortrait() } },
                    enabled = enabled && !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { Text(tr(R.string.buddy_portrait_random)) }
                OutlinedButton(
                    onClick = {
                        if (!busy && enabled) picker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    enabled = enabled && !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) { Text(tr(R.string.buddy_portrait_pick)) }
            }
        }
        if (busy) {
            Text(
                tr(R.string.buddy_portrait_busy),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (failed) {
            Text(
                tr(R.string.buddy_portrait_failed),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
