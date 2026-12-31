package dev.armyja.cindylite.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.icu.text.BreakIterator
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import dev.armyja.cindylite.im.imageUploads
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

@Composable
internal fun BuddyAvatar(name: String, avatar: String?, size: Dp) {
    val url = remember(avatar) { buddyAvatarUrl(avatar) }
    val photo = if (url != null) key(url) {
        val context = LocalContext.current.applicationContext
        val cache = remember(context) { BuddyPhotos.cache(context) }
        var bitmap by remember(cache) { mutableStateOf(cache.peek(url)) }
        LaunchedEffect(cache) { if (bitmap == null) bitmap = cache.request(url).await() }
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

internal fun preloadBuddyAvatars(context: Context, values: List<String?>) {
    if (values.isNotEmpty()) BuddyPhotos.cache(context.applicationContext).preload(values)
}

internal fun clearBuddyAvatarCache(context: Context? = null) {
    BuddyPhotos.clear(context?.applicationContext)
}

private fun avatarDirectory(context: Context) = File(context.cacheDir, "public-avatars-v1")

private object BuddyPhotos {
    private val housekeeping = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var current: ThumbnailCache<Bitmap>? = null
    private var clearing: Job? = null

    @Synchronized
    fun cache(context: Context): ThumbnailCache<Bitmap> = current ?: ThumbnailCache(
        files = { AvatarFiles(avatarDirectory(context)) }, previous = clearing,
        fetch = ::fetchThumbnail, encode = ::encodeThumbnail, decode = ::decodeThumbnail
    ).also { current = it }

    @Synchronized
    fun clear(context: Context?) {
        val old = current
        current = null
        val prior = clearing
        old?.cancel()
        // A new account cannot read the directory until every older writer has exited.
        clearing = housekeeping.launch {
            prior?.join()
            try {
                if (old != null) old.purge()
                else if (context != null) AvatarFiles(avatarDirectory(context)).clear()
            } catch (_: IOException) {
                // The OS may already have removed the cache directory.
            } catch (_: SecurityException) {
                // No alternate storage outside the app cache.
            }
        }
    }
}

private const val ThumbnailSide = 192
private const val ThumbnailBytes = 192 * 1024
private const val ThumbnailLifetime = 24 * 60 * 60 * 1000L

/** The only persisted bytes are regenerated PNG thumbnails. Names never contain object paths. */
internal class AvatarFiles(
    private val dir: File,
    private val maxBytes: Long = 8L * 1024 * 1024,
    private val maxCount: Int = 192
) {
    private fun file(url: HttpUrl): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toString().toByteArray())
        return File(dir, Base64.getUrlEncoder().withoutPadding().encodeToString(digest) + ".png")
    }

    class Hit(val bytes: ByteArray, val storedAt: Long)

    @Synchronized
    fun read(url: HttpUrl, now: Long): Hit? {
        val target = file(url)
        val saved = target.lastModified()
        val length = target.length()
        if (length !in 1L..ThumbnailBytes.toLong() || saved <= 0 || saved > now ||
            now - saved >= ThumbnailLifetime) {
            if (saved != 0L) target.delete()
            return null
        }
        val bytes = ByteArray(length.toInt())
        DataInputStream(target.inputStream()).use { it.readFully(bytes) }
        return Hit(bytes, saved)
    }

    @Synchronized
    fun write(url: HttpUrl, bytes: ByteArray, now: Long) {
        if (bytes.size !in 1..ThumbnailBytes || bytes.size > maxBytes) return
        if (!dir.isDirectory && !dir.mkdirs()) return
        val target = file(url)
        val temp = File(dir, ".pending")
        try {
            temp.writeBytes(bytes)
            temp.setLastModified(now)
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
        var used = 0L
        var count = 0
        dir.listFiles()?.map { it to it.lastModified() }?.sortedByDescending { it.second }?.forEach { (entry, time) ->
            val length = entry.length()
            if (now - time >= ThumbnailLifetime || count >= maxCount ||
                length !in 1L..ThumbnailBytes.toLong() || used + length > maxBytes) entry.delete()
            else {
                used += length
                count++
            }
        }
    }

    @Synchronized
    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
    }
}

/** One account owns the jobs. A disappearing LazyColumn row only stops awaiting the result. */
internal class ThumbnailCache<T : Any>(
    files: () -> AvatarFiles,
    private val fetch: suspend (HttpUrl) -> T?,
    private val encode: (T) -> ByteArray?,
    private val decode: (ByteArray) -> T?,
    private val previous: Job? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    dispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private class Entry<T>(val image: T?, val storedAt: Long)
    private val disk by lazy(files)
    private val session = SupervisorJob()
    private val scope = CoroutineScope(session + dispatcher)
    private val entries = LinkedHashMap<HttpUrl, Entry<T>>(32, .75f, true)
    private val loading = mutableMapOf<HttpUrl, Deferred<T?>>()
    private val downloads = Semaphore(4)
    private val warmers = Semaphore(2)

    fun preload(values: List<String?>) {
        scope.launch {
            values.asSequence().mapNotNull(::buddyAvatarUrl).distinct().take(48).forEach { url ->
                ensureActive()
                // Leave space for rows that become visible while a roster is warming up.
                launch { warmers.withPermit { request(url).await() } }
            }
        }
    }

    private fun fresh(url: HttpUrl): Entry<T>? {
        val hit = entries[url] ?: return null
        val lifetime = if (hit.image == null) 30_000L else ThumbnailLifetime
        return hit.takeIf { clock() - it.storedAt in 0L until lifetime }
    }

    @Synchronized
    fun peek(url: HttpUrl): T? = fresh(url)?.image

    @Synchronized
    fun request(url: HttpUrl): Deferred<T?> {
        if (!session.isActive) return CompletableDeferred<T?>(value = null)
        fresh(url)?.let { return CompletableDeferred<T?>(value = it.image) }
        loading[url]?.let { return it }
        val result = scope.async(start = CoroutineStart.LAZY) {
            previous?.join()
            if (buddyAvatarUrl(url.toString()) != url) return@async null
            val entry = load(url)
            synchronized(this@ThumbnailCache) {
                ensureActive()
                entries[url] = entry
                // At most 48 decoded 192-pixel thumbnails, including negative entries.
                if (entries.size > 48) entries.remove(entries.keys.first())
            }
            entry.image
        }
        loading[url] = result
        result.invokeOnCompletion { synchronized(this) { loading.remove(url) } }
        result.start()
        return result
    }

    private suspend fun load(url: HttpUrl): Entry<T> {
        try {
            disk.read(url, clock())?.let { hit ->
                decode(hit.bytes)?.let { return Entry(it, hit.storedAt) }
            }
        } catch (_: Exception) {
            // A corrupt or evicted thumbnail is a cache miss.
        }
        val image = try {
            downloads.withPermit { fetch(url) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val time = clock()
        currentCoroutineContext().ensureActive()
        if (image != null) {
            try {
                encode(image)?.let { disk.write(url, it, time) }
            } catch (_: Exception) {
                // Storage is disposable. Keep the decoded thumbnail available in memory.
            }
        }
        return Entry(image, time)
    }

    fun cancel() {
        session.cancel()
        synchronized(this) { entries.clear() }
    }

    suspend fun purge() {
        session.join()
        disk.clear()
    }
}

private fun encodeThumbnail(image: Bitmap): ByteArray? {
    if (image.width !in 1..ThumbnailSide || image.height !in 1..ThumbnailSide) return null
    val output = ByteArrayOutputStream()
    if (!image.compress(Bitmap.CompressFormat.PNG, 100, output)) return null
    return output.toByteArray()
}

private fun decodeThumbnail(bytes: ByteArray): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    if (options.outMimeType != "image/png" || options.outWidth !in 1..ThumbnailSide ||
        options.outHeight !in 1..ThumbnailSide) return null
    options.inJustDecodeBounds = false
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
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
            // Read and decode on the bounded OkHttp dispatcher. The original response is never saved.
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
    while (maxOf(width, height) > ThumbnailSide * options.inSampleSize) options.inSampleSize *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.takeIf {
        it.width in 1..ThumbnailSide && it.height in 1..ThumbnailSide
    }
}
