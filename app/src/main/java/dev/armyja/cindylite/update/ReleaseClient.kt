package dev.armyja.cindylite.update

import dev.armyja.cindylite.net.withCancellableCall
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val PROJECT = "armyja/cindy-android"
private const val LATEST = "https://api.github.com/repos/$PROJECT/releases/latest"
private const val MAX_APK = 8L * 1024 * 1024
private const val CHECK_INTERVAL_NS = 60L * 60 * 1_000_000_000
private val stable = Regex("""(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})""")
private val digestPattern = Regex("sha256:[a-f0-9]{64}")
private val allowedRedirects = setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")

internal class InvalidUpdate : IOException()

private fun verify(ok: Boolean) {
    if (!ok) throw InvalidUpdate()
}

internal fun newerVersion(remote: String, local: String): Boolean {
    if (!stable.matches(remote) || !stable.matches(local)) return false
    val current = local.split('.')
    for ((index, part) in remote.split('.').withIndex()) {
        val comparison = part.toInt().compareTo(current[index].toInt())
        if (comparison != 0) return comparison > 0
    }
    return false
}

internal class AppRelease private constructor(val version: String, val size: Long, val sha256: String) {
    val url: String = "https://github.com/$PROJECT/releases/download/v$version/Cindy-Lite-$version.apk"

    companion object {
        fun parse(data: JSONObject): AppRelease {
            verify(data.opt("draft") == false && data.opt("prerelease") == false)
            val tag = data.optString("tag_name")
            val version = tag.removePrefix("v")
            verify(tag.startsWith("v") && stable.matches(version))
            val assets = data.getJSONArray("assets")
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .singleOrNull { it.opt("name") == "Cindy-Lite-$version.apk" } ?: throw InvalidUpdate()
            val digest = apk.optString("digest")
            val size = apk.getLong("size")
            verify(apk.opt("state") == "uploaded" && size in 1..MAX_APK && digestPattern.matches(digest))
            val release = AppRelease(version, size, digest.removePrefix("sha256:"))
            verify(apk.opt("browser_download_url") == release.url)
            return release
        }
    }
}

internal fun safeAssetRedirect(url: HttpUrl): Boolean = url.isHttps && url.port == 443 &&
    url.host in allowedRedirects && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null

internal fun ByteArray.sha256Hex(): String = MessageDigest.getInstance("SHA-256").digest(this).hex()
private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

private fun matches(file: File, release: AppRelease): Boolean {
    if (!file.isFile || file.length() != release.size) return false
    val hash = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { source ->
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val count = source.read(buffer)
            if (count == -1) break
            hash.update(buffer, 0, count)
        }
    }
    return hash.digest().hex() == release.sha256
}

/** Foreground-only public GitHub requests. No Cindy cookies, credentials, or automatic redirects. */
internal class ReleaseClient(
    client: OkHttpClient = OkHttpClient(),
    private val now: () -> Long = System::nanoTime
) {
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(90, TimeUnit.SECONDS).build()
    private val metadata = http.newBuilder().callTimeout(12, TimeUnit.SECONDS).build()
    private val checking = Mutex()
    private val downloading = Mutex()
    private var latest: AppRelease? = null
    private var checked: Long? = null

    suspend fun check(force: Boolean = false): AppRelease? = checking.withLock {
        checked?.let { if (!force && now() - it in 0L until CHECK_INTERVAL_NS) return latest }
        val request = Request.Builder().url(LATEST).header("Accept", "application/vnd.github+json").build()
        val result = withCancellableCall(metadata, request) { response ->
            if (response.code == 404) return@withCancellableCall null
            if (response.code != 200) throw IOException()
            val source = response.body?.source() ?: throw IOException()
            verify(!source.request(262_145L))
            AppRelease.parse(JSONObject(source.readUtf8()))
        }
        checked = now()
        latest = result
        result
    }

    suspend fun download(
        release: AppRelease, cacheDir: File, current: String,
        verifyPackage: (File, String) -> Boolean, progress: (Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        downloading.withLock {
            verify(newerVersion(release.version, current))
            val directory = File(cacheDir, "lite-updates")
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException()
            val apk = File(directory, release.sha256 + ".apk")
            for (old in directory.listFiles().orEmpty()) if (old != apk) old.delete()
            if (matches(apk, release) && verifyPackage(apk, release.version)) return@withLock apk
            if (apk.exists() && !apk.delete()) throw IOException()
            val part = File.createTempFile("incoming-", ".apk", directory)
            try {
                withTimeoutOrNull(120_000) { receive(release, part, progress) } ?: throw IOException()
                ensureActive()
                verify(matches(part, release) && verifyPackage(part, release.version))
                ensureActive()
                if (!part.renameTo(apk)) throw IOException()
                apk
            } finally {
                part.delete()
            }
        }
    }

    private suspend fun receive(release: AppRelease, file: File, progress: (Int) -> Unit) {
        var url = release.url.toHttpUrl()
        repeat(3) {
            val request = Request.Builder().url(url).header("Accept", "application/octet-stream").build()
            val next = withCancellableCall(http, request) { response ->
                if (response.isRedirect) {
                    val location = response.header("Location") ?: throw InvalidUpdate()
                    val redirect = url.resolve(location) ?: throw InvalidUpdate()
                    verify(safeAssetRedirect(redirect))
                    return@withCancellableCall redirect
                }
                if (response.code != 200) throw IOException()
                val body = response.body ?: throw IOException()
                verify(body.contentLength() == -1L || body.contentLength() == release.size)
                var received = 0L
                var percent = 0
                val input = body.byteStream()
                val buffer = ByteArray(32 * 1024)
                file.outputStream().use { out ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count == -1) break
                        received += count
                        verify(received <= release.size)
                        out.write(buffer, 0, count)
                        val value = (received * 100 / release.size).toInt()
                        if (value != percent) {
                            percent = value
                            progress(value)
                        }
                    }
                }
                verify(received == release.size)
                null
            } ?: return
            url = next
        }
        throw InvalidUpdate()
    }
}
