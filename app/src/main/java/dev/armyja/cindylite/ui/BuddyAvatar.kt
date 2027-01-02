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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import dev.armyja.cindylite.auth.AccountPortrait
import dev.armyja.cindylite.auth.accountAvatarUrl
import dev.armyja.cindylite.auth.publicAvatarUrl
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.im.chatAvatarUrl
import dev.armyja.cindylite.im.chatSymbol
import dev.armyja.cindylite.im.PRESET_CINDY
import dev.armyja.cindylite.im.PRESET_DASH
import dev.armyja.cindylite.im.PRESET_LIZI
import dev.armyja.cindylite.im.imageUploads
import dev.armyja.cindylite.im.GroupFace
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Composable
internal fun BuddyAvatar(name: String, avatar: String?, size: Dp) {
    val url = remember(avatar) { buddyAvatarUrl(avatar) }
    Avatar(name, avatar, size, url, buddyPhotos, "")
}

@Composable
internal fun MemberAvatar(name: String, avatar: String?, size: Dp) {
    val url = remember(avatar) { chatAvatarUrl(avatar) }
    Avatar(name, avatar, size, url, buddyPhotos, "", member = true)
}

@Composable
internal fun GroupAvatar(name: String, avatar: String?, faces: List<GroupFace>, size: Dp) {
    when {
        avatar != null || faces.isEmpty() -> MemberAvatar(name, avatar, size)
        faces.size == 1 -> MemberAvatar(faces[0].name.ifBlank { name }, faces[0].avatar, size)
        else -> Box(Modifier.size(size)) {
            for (index in 0..1) {
                val face = faces[index]
                Box(Modifier.align(if (index == 0) Alignment.TopStart else Alignment.BottomEnd)) {
                    MemberAvatar(face.name.ifBlank { name }, face.avatar, size * .64f)
                }
            }
        }
    }
}

@Composable
internal fun ProfileAvatar(portrait: AccountPortrait, size: Dp) {
    Avatar(portrait.name, null, size, portrait.url, accountPhotos, portrait.owner)
}

@Composable
private fun Avatar(name: String, avatar: String?, size: Dp, url: HttpUrl?, photos: AvatarStore, owner: String,
                   member: Boolean = false) {
    val photo = if (url != null) key(owner, url) {
        val context = LocalContext.current.applicationContext
        val cache = remember(context, photos) { photos.cache(context, owner) }
        if (photos === accountPhotos) {
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            val last by cache.profile.collectAsStateWithLifecycle()
            LaunchedEffect(cache, lifecycle) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    if (cache.request(url, recover = true).await() == null) {
                        delay(1_600L)
                        cache.request(url, recover = true).await()
                    }
                }
            }
            last?.takeIf { it.first == url }?.second ?: cache.peek(url)
        } else {
            var bitmap by remember(cache) { mutableStateOf(cache.peek(url)) }
            if (bitmap == null) {
                val lifecycle = LocalLifecycleOwner.current.lifecycle
                LaunchedEffect(cache, lifecycle, member) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        bitmap = if (member) cache.visiblePicture(url) else cache.request(url).await()
                    }
                }
            }
            bitmap
        }
    } else null
    val colors = MaterialTheme.colorScheme
    val (background, foreground) = when ((name.hashCode() ushr 1) % 3) {
        0 -> colors.primaryContainer to colors.onPrimaryContainer
        1 -> colors.secondaryContainer to colors.onSecondaryContainer
        else -> colors.tertiaryContainer to colors.onTertiaryContainer
    }
    val preset = when (avatar) {
        PRESET_CINDY -> R.drawable.avatar_preset_cindy
        PRESET_DASH -> R.drawable.avatar_preset_dash
        PRESET_LIZI -> R.drawable.avatar_preset_lizi
        else -> null
    }
    val description = if (member) tr(R.string.chat_member_picture, name) else null
    Box(
        Modifier.size(size).clip(CircleShape).background(background).clearAndSetSemantics {
            if (description != null) contentDescription = description
        },
        contentAlignment = Alignment.Center
    ) {
        if (preset != null) {
            Image(painterResource(preset), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else if (photo != null) {
            Image(remember(photo) { photo.asImageBitmap() }, null, Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop)
        } else {
            val glyph = remember(name, avatar) {
                val single = avatar?.takeIf { it.length in 1..64 && firstGlyph(it) == it }
                chatSymbol(avatar) ?: single ?: firstGlyph(name.take(96).trimStart()) ?: "?"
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

internal fun buddyAvatarUrl(value: String?): HttpUrl? = publicAvatarUrl(value)

internal const val PUBLIC_AVATAR_FOLDER = "public-avatars-v1"
private const val ACCOUNT_AVATAR_FOLDER = "account-avatars-v1"
private val buddyPhotos = AvatarStore(PUBLIC_AVATAR_FOLDER, ::chatAvatarUrl)
private val accountPhotos = AvatarStore(ACCOUNT_AVATAR_FOLDER, ::accountAvatarUrl, maxCount = 2)

// Exposed only to the existing diagnostic dump. No URL, account ID or exception text.
internal fun profileImageStatus(portrait: AccountPortrait?): String {
    val url = portrait?.url ?: return "unavailable"
    val source = if (url.host.endsWith(".googleusercontent.com")) "google" else "cindy"
    return accountPhotos.status(portrait.owner, url) + " source=" + source
}

internal fun preloadBuddyAvatars(context: Context, values: List<String?>) {
    if (values.isNotEmpty()) buddyPhotos.cache(context.applicationContext).preload(values)
}

internal suspend fun avatarDiskBytes(context: Context): Long = withContext(Dispatchers.IO) {
    listOf(PUBLIC_AVATAR_FOLDER, ACCOUNT_AVATAR_FOLDER).sumOf { folder ->
        File(context.cacheDir, folder).listFiles()?.sumOf { it.length() } ?: 0L
    }
}

internal fun clearBuddyAvatarCache(context: Context): List<Job> = listOf(
    buddyPhotos.clear(context.applicationContext), accountPhotos.clear(context.applicationContext)
)

private class AvatarStore(
    private val folder: String, private val validate: (String?) -> HttpUrl?, private val maxCount: Int = 192
) {
    private val housekeeping = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var current: ThumbnailCache<Bitmap>? = null
    private var clearing: Job? = null
    private var activeOwner = ""

    @Synchronized
    fun status(owner: String, url: HttpUrl): String =
        if (activeOwner == owner) current?.status(url) ?: "idle" else "idle"

    @Synchronized
    fun cache(context: Context, owner: String = ""): ThumbnailCache<Bitmap> {
        if (current != null && activeOwner != owner) clear(context)
        activeOwner = owner
        return current ?: ThumbnailCache(
            files = { AvatarFiles(File(context.cacheDir, folder), maxCount = maxCount, owner = owner) },
            previous = clearing, validate = validate,
            fetch = { fetchThumbnail(it, owner.isNotEmpty()) }, encode = ::encodeThumbnail, decode = ::decodeThumbnail
        ).also { current = it }
    }

    @Synchronized
    fun clear(context: Context): Job {
        val old = current
        current = null
        activeOwner = ""
        val prior = clearing
        old?.cancel()
        // A new account cannot read the directory until every older writer has exited.
        return housekeeping.launch {
            prior?.join()
            try {
                if (old != null) old.purge()
                else AvatarFiles(File(context.cacheDir, folder)).clear()
            } catch (_: IOException) {
                // The OS may already have removed the cache directory.
            } catch (_: SecurityException) {
                // No alternate storage outside the app cache.
            }
        }.also { clearing = it }
    }
}

private const val ThumbnailSide = 192
private const val ThumbnailBytes = 192 * 1024
private const val ThumbnailLifetime = 24 * 60 * 60 * 1000L

/** The only persisted bytes are regenerated PNG thumbnails. Names never contain object paths. */
internal class AvatarFiles(
    private val dir: File,
    private val maxBytes: Long = 8L * 1024 * 1024,
    private val maxCount: Int = 192,
    private val owner: String = ""
) {
    private fun file(url: HttpUrl): File {
        val key = if (owner.isEmpty()) url.toString() else "$owner\u0000$url"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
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
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val validate: (String?) -> HttpUrl? = ::buddyAvatarUrl
) {
    private class Entry<T>(val image: T?, val storedAt: Long, val retries: Int = 0, val failure: String = "invalid")
    val profile = MutableStateFlow<Pair<HttpUrl, T>?>(null)
    private val disk by lazy(files)
    private val session = SupervisorJob()
    private val scope = CoroutineScope(session + dispatcher)
    private val entries = LinkedHashMap<HttpUrl, Entry<T>>(32, .75f, true)
    private val loading = mutableMapOf<HttpUrl, Deferred<T?>>()
    private val downloads = Semaphore(4)
    private val warmers = Semaphore(2)

    fun preload(values: List<String?>) {
        scope.launch {
            // Preload only known public roster objects. External chat hosts require a visible member.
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
    fun status(url: HttpUrl): String {
        if (url in loading) return "pending"
        val entry = fresh(url) ?: return "idle"
        return if (entry.image != null) "decoded" else entry.failure
    }

    /** Retries are visible-row work. All rows for the same URL share the request and the retry cap. */
    suspend fun visiblePicture(url: HttpUrl): T? {
        request(url).await()?.let { return it }
        repeat(2) { attempt ->
            when (status(url)) {
                "dns", "network", "timeout", "server", "pending" -> Unit
                else -> return peek(url)
            }
            delay(if (attempt == 0) 1_600L else 3_200L)
            request(url, recover = true, publishProfile = false).await()?.let { return it }
        }
        return null
    }

    @Synchronized
    fun request(url: HttpUrl, recover: Boolean = false, publishProfile: Boolean = recover): Deferred<T?> {
        if (!session.isActive) return CompletableDeferred<T?>(value = null)
        loading[url]?.let { return it }
        val prior = fresh(url)
        if (prior != null && (prior.image != null || !recover || prior.retries >= 2 ||
                clock() - prior.storedAt < 1_500L)) return CompletableDeferred<T?>(value = prior.image)
        val result = scope.async(start = CoroutineStart.LAZY) {
            previous?.join()
            if (validate(url.toString()) != url) return@async null
            val entry = load(url)
            synchronized(this@ThumbnailCache) {
                ensureActive()
                entries[url] = if (prior == null || entry.image != null) entry
                    else Entry(null, entry.storedAt, prior.retries + 1, entry.failure)
                if (publishProfile && entry.image != null) profile.value = url to entry.image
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
        } catch (e: IOException) {
            // Do not store the exception, response or URL as part of diagnostics.
            val reason = when (e) {
                is java.net.UnknownHostException -> "dns"
                is AvatarTimeout -> e.diagnostic
                is InterruptedIOException -> "timeout"
                is javax.net.ssl.SSLException -> "tls"
                is AvatarResponseError -> e.reason
                else -> "network"
            }
            return Entry(null, clock(), failure = reason)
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
        synchronized(this) {
            entries.clear()
            profile.value = null
        }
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
private class AvatarResponseError(val reason: String) : IOException()
private class AvatarTimeout(val diagnostic: String) : InterruptedIOException()

/** Per-call phase only, retained with a failed cache entry for at most 30 seconds. */
internal class PhotoTiming(private val now: () -> Long = System::nanoTime) : EventListener() {
    private val start = now()
    @Volatile private var phase = "queue"
    override fun dnsStart(call: Call, domainName: String) { phase = "dns" }
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) { phase = "connect" }
    override fun secureConnectStart(call: Call) { phase = "tls" }
    override fun requestHeadersStart(call: Call) { phase = "headers" }
    override fun responseHeadersEnd(call: Call, response: Response) { phase = "body" }

    fun failure(error: IOException): IOException {
        if (error !is InterruptedIOException) return error
        val elapsed = TimeUnit.NANOSECONDS.toMillis(now() - start)
        return AvatarTimeout("timeout phase=$phase elapsed_ms=$elapsed")
    }
}

private val imageTypes = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
private val photoClient by lazy {
    OkHttpClient.Builder()
        .eventListenerFactory { it.request().tag(PhotoTiming::class.java) ?: EventListener.NONE }
        .dns(imageUploads.dns) // Reuse only the public-address filter, never credentials or cookies.
        .dispatcher(Dispatcher().apply { maxRequests = 1; maxRequestsPerHost = 1 })
        .followRedirects(false)
        .followSslRedirects(false)
        // An idempotent public image GET may need the second address on a dual-stack network.
        .retryOnConnectionFailure(true)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()
}

/** The account client keeps its own strict allowlist and no redirects. Chat GETs have no cookies,
 * auth headers or proxy routing. Rebuild each hop after validation under the same call deadline. */
private val memberPhotoClient by lazy {
    // Keep the three-call budget but reserve one slot for the signed-in account.
    photoClient.newBuilder()
        .dispatcher(Dispatcher().apply { maxRequests = 2; maxRequestsPerHost = 2 })
        .proxy(Proxy.NO_PROXY).addInterceptor(AvatarRedirects).build()
}

internal object AvatarRedirects : okhttp3.Interceptor {
    override fun intercept(chain: okhttp3.Interceptor.Chain): Response {
        var url = chatAvatarUrl(chain.request().url.toString()) ?: throw AvatarResponseError("redirect")
        repeat(4) { hop ->
            val response = chain.proceed(Request.Builder().url(url).build())
            if (!response.isRedirect) return response
            val location = response.use { it.header("Location") }
            if (hop == 3 || location == null || location.length > 4096 || '\\' in location ||
                location.any { it.isWhitespace() || it.isISOControl() } ||
                '@' in location.substringAfter("://").removePrefix("//").substringBefore('/')) {
                throw AvatarResponseError("redirect")
            }
            url = chatAvatarUrl(url.resolve(location)?.toString()) ?: throw AvatarResponseError("redirect")
        }
        throw AvatarResponseError("redirect")
    }
}

private suspend fun fetchThumbnail(url: HttpUrl, account: Boolean): Bitmap? = suspendCancellableCoroutine { pending ->
    val timing = if (account) PhotoTiming() else null
    val client = if (account) photoClient else memberPhotoClient
    val call = client.newCall(Request.Builder().url(url).tag(PhotoTiming::class.java, timing).build())
    pending.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = pending.resumeWithException(timing?.failure(e) ?: e)

        override fun onResponse(call: Call, response: Response) {
            // Read and decode on the bounded OkHttp dispatcher. The original response is never saved.
            val bitmap = try {
                response.use { if (pending.isActive) it.thumbnail(account) else null }
            } catch (e: IOException) {
                pending.resumeWithException(timing?.failure(e) ?: e)
                return
            } catch (_: RuntimeException) {
                null
            }
            pending.resume(bitmap)
        }
    })
}

private fun Response.thumbnail(account: Boolean): Bitmap? {
    if (code != 200) throw AvatarResponseError(when {
        isRedirect -> "redirect"
        !account && (code == 408 || code in 500..599) -> "server"
        else -> "http"
    })
    val payload = body ?: return null
    val type = payload.contentType()?.let { it.type + "/" + it.subtype }
    val untyped = account && (type == null || type == "application/octet-stream")
    if ((!untyped && type !in imageTypes) || payload.contentLength() > ImageByteLimit) return null
    val source = payload.source()
    if (source.request(ImageByteLimit + 1)) return null
    val bytes = source.readByteArray()
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val width = options.outWidth
    val height = options.outHeight
    if (options.outMimeType !in imageTypes || (!untyped && options.outMimeType != type) ||
        width !in 1..8192 || height !in 1..8192 ||
        width.toLong() * height > 16_777_216L) return null
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (maxOf(width, height) > ThumbnailSide * options.inSampleSize) options.inSampleSize *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.takeIf {
        it.width in 1..ThumbnailSide && it.height in 1..ThumbnailSide
    }
}
