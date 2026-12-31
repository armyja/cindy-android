package dev.armyja.cindylite.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.icu.text.BreakIterator
import android.os.SystemClock
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import dev.armyja.cindylite.im.imageUploads
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

@Composable
internal fun BuddyAvatar(name: String, avatar: String?, size: Dp) {
    val url = remember(avatar) { buddyAvatarUrl(avatar) }
    val photo = if (url != null) key(url) {
        val cache = BuddyPhotos.current
        var bitmap by remember(cache) { mutableStateOf(cache.peek(url)) }
        LaunchedEffect(cache) { if (bitmap == null) bitmap = cache.get(url) }
        bitmap
    } else null
    val colors = MaterialTheme.colorScheme
    val (background, foreground) = when ((name.hashCode() ushr 1) % 3) {
        0 -> colors.primaryContainer to colors.onPrimaryContainer
        1 -> colors.secondaryContainer to colors.onSecondaryContainer
        else -> colors.tertiaryContainer to colors.onTertiaryContainer
    }
    Box(
        Modifier.size(size).clip(CircleShape).background(background).clearAndSetSemantics {},
        contentAlignment = Alignment.Center
    ) {
        if (photo != null) {
            Image(remember(photo) { photo.asImageBitmap() }, null, Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop)
        } else {
            val glyph = remember(name, avatar) {
                val single = avatar?.takeIf { it.length in 1..64 && firstGlyph(it) == it }
                single ?: firstGlyph(name.take(96).trimStart()) ?: "?"
            }
            val font = with(LocalDensity.current) { (size * .5f).toSp() }
            Text(glyph, color = foreground, fontWeight = FontWeight.SemiBold,
                fontSize = font, lineHeight = font * 1.25f, maxLines = 1)
        }
    }
}

// Preserve multi-codepoint emoji (including skin tones, flags and joined families).
private fun firstGlyph(text: String): String? {
    if (text.isBlank() || text.first().isISOControl()) return null
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text)
    val end = iterator.next()
    if (end !in 1..64) return null
    val first = text.codePointAt(0)
    if (Character.getType(first) == Character.FORMAT.toInt() || first in 0xd800..0xdfff) return null
    return text.substring(0, end)
}

// Only public Global avatar objects. Presets and managed peer references are not web paths.
private val publicAvatar = Regex(
    """https://(?:hotfix|oss)\.cindy\.app/cindy/public/avatar/(?:[A-Za-z0-9_-]{1,128}/){1,4}[A-Za-z0-9_-]{1,128}\.(?:png|jpe?g|webp|gif)"""
)

internal fun buddyAvatarUrl(value: String?): HttpUrl? {
    if (value == null || value.length !in 1..1024 || !publicAvatar.matches(value)) return null
    return value.toHttpUrlOrNull()?.takeIf { it.toString() == value }
}

// A request finishing after logout can only update the previous cache instance.
private object BuddyPhotos {
    var current by mutableStateOf(ThumbnailCache())
}

internal fun clearBuddyAvatarCache() {
    BuddyPhotos.current = ThumbnailCache()
}

private class ThumbnailCache {
    private class Entry(val image: Bitmap?, val created: Long = SystemClock.elapsedRealtime())
    private val entries = object : LruCache<HttpUrl, Entry>(4 * 1024 * 1024) {
        override fun sizeOf(key: HttpUrl, value: Entry) =
            maxOf(32 * 1024, value.image?.allocationByteCount ?: 0)
    }
    private val locks = Array(12) { Mutex() }

    fun peek(url: HttpUrl): Bitmap? = entries.get(url)?.image

    suspend fun get(url: HttpUrl): Bitmap? = locks[(url.hashCode() ushr 1) % locks.size].withLock {
        val hit = entries.get(url)
        if (hit != null && (hit.image != null || SystemClock.elapsedRealtime() - hit.created < 30_000)) {
            return@withLock hit.image
        }
        withContext(Dispatchers.IO) { fetchThumbnail(url) }.also { entries.put(url, Entry(it)) }
    }
}

private const val ImageByteLimit = 5L * 1024 * 1024
private val imageTypes = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
private val photoClient by lazy {
    OkHttpClient.Builder()
        .dns(imageUploads.dns) // Reuse only the public-address filter, never credentials or cookies.
        .dispatcher(Dispatcher().apply { maxRequests = 3; maxRequestsPerHost = 2 })
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()
}

private suspend fun fetchThumbnail(url: HttpUrl): Bitmap? = suspendCancellableCoroutine { pending ->
    val call = photoClient.newCall(Request.Builder().url(url).build())
    pending.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = pending.resume(null)

        override fun onResponse(call: Call, response: Response) {
            // Read and decode on the bounded OkHttp dispatcher. No disk cache or URL logging.
            val bitmap = try {
                response.use { if (pending.isActive) it.thumbnail() else null }
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {
                null
            }
            pending.resume(bitmap)
        }
    })
}

private fun Response.thumbnail(): Bitmap? {
    if (code != 200) return null
    val payload = body ?: return null
    val type = payload.contentType()?.let { it.type + "/" + it.subtype } ?: return null
    if (type !in imageTypes || payload.contentLength() > ImageByteLimit) return null
    val source = payload.source()
    if (source.request(ImageByteLimit + 1)) return null
    val bytes = source.readByteArray()
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val width = options.outWidth
    val height = options.outHeight
    if (options.outMimeType != type || width !in 1..8192 || height !in 1..8192 ||
        width.toLong() * height > 16_777_216L) return null
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (maxOf(width, height) > 192 * options.inSampleSize) options.inSampleSize *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}
