package dev.armyja.cindylite.ui

import dev.armyja.cindylite.auth.accountAvatarUrl
import dev.armyja.cindylite.im.chatAvatarUrl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BuddyAvatarTest {
    private val path = "/cindy/public/avatar/owner-1/a_1.png"
    private val url = "https://hotfix.cindy.app$path".toHttpUrl()
    private var now = 1_750_000_000_000L
    @get:Rule val temp = TemporaryFolder()

    @Test fun visibleChatPhotosShareRetriesAndNeverPublishAsAccount() = runTest {
        val photo = "https://photo.example.org/u?v=1".toHttpUrl()
        for (succeed in listOf(true, false)) {
            var calls = 0
            val cache = ThumbnailCache<String>(files = { AvatarFiles(temp.newFolder()) },
                fetch = {
                    calls++
                    if (calls < 3 || !succeed) throw java.io.IOException()
                    "ok"
                },
                encode = { null }, decode = { null }, dispatcher = StandardTestDispatcher(testScheduler),
                clock = { testScheduler.currentTime }, validate = ::chatAvatarUrl)
            val results = List(30) { async { cache.visiblePicture(photo) } }.map { it.await() }
            assertEquals(setOf(if (succeed) "ok" else null), results.toSet())
            assertEquals(results.first(), cache.visiblePicture(photo))
            assertEquals(3, calls)
            assertNull(cache.profile.value)
            cache.cancel()
        }
    }

    @Test fun redirectValidatesEachHopAndDropsAllHeaders() {
        fun read(vararg locations: String): Int {
            var calls = 0
            val client = OkHttpClient.Builder().addInterceptor(AvatarRedirects).addInterceptor { chain ->
                val request = chain.request()
                assertEquals("GET", request.method)
                assertEquals(0, request.headers.size)
                val next = locations.getOrNull(calls++)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .apply { if (next != null) header("Location", next) }
                    .code(if (next != null) 302 else 200).message("mock").body("".toResponseBody()).build()
            }.build()
            client.newCall(Request.Builder().url(url).header("X-Private", "fixture").build())
                .execute().use { assertEquals(200, it.code) }
            return calls
        }
        assertEquals(3, read("/resized", "https://img.example.org/view?w=128"))
        for (location in listOf("//name@cdn.example.org/a", "http://cdn.example.org/",
            "https://[::1]/a", "https://localhost/a", "https://127.0.0.1/a", "//@example.org/a")) {
            assertThrows(java.io.IOException::class.java) { read("/ok", location) }
        }
        assertThrows(java.io.IOException::class.java) { read("/a", "/b", "/c", "/d") }
    }

    // Replace Android bitmap I/O with a deterministic codec. No host or credentials are used.
    private fun TestScope.cache(dir: File, prior: Job? = null, fetch: suspend (HttpUrl) -> String?) =
        ThumbnailCache(files = { AvatarFiles(dir) }, fetch = fetch,
            encode = { "tiny-$it".toByteArray() },
            decode = { it.decodeToString().takeIf { text -> text.startsWith("tiny-") }?.removePrefix("tiny-") },
            previous = prior, clock = { now }, dispatcher = StandardTestDispatcher(testScheduler))

    @Test fun timeoutPhaseIsPerRequestAndContainsNoProfileOrAddress() = runTest {
        val timer = PhotoTiming { now * 1_000_000L }
        val call = okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url(url).build())
        val cache = cache(temp.newFolder()) {
            timer.dnsStart(call, url.host)
            timer.connectStart(call, java.net.InetSocketAddress.createUnresolved(url.host, 443), java.net.Proxy.NO_PROXY)
            now += 9876
            throw timer.failure(java.net.SocketTimeoutException("sensitive ${url.encodedPath}"))
        }
        assertNull(cache.request(url, recover = true).await())
        assertEquals("timeout phase=connect elapsed_ms=9876", cache.status(url))
        now += 30_000
        assertEquals("idle", cache.status(url))
        cache.cancel()
    }

    @Test fun onlyPublicGlobalImageObjectsPass() {
        listOf("hotfix", "oss").forEach { host ->
            val input = "https://$host.cindy.app$path"
            assertEquals(input, buddyAvatarUrl(input)?.toString())
        }
    }

    @Test fun accountOnlyAllowsUnsignedCindyAndGoogleProfilePictures() {
        val google = "https://lh3.googleusercontent.com/a/account=s96-c"
        assertEquals(url, accountAvatarUrl(url.toString()))
        for (picture in listOf(google,
            "https://lh4.googleusercontent.com/a-/ALV-UjExample_1=s128-c-k-c0x00ffffff-no-rj",
            "https://lh6.googleusercontent.com/ogw/AKPQZExample=s96-c",
            "https://lh5.googleusercontent.com/a/Example=w96-h96-c")) {
            assertEquals(picture, accountAvatarUrl(picture)?.toString())
            assertNull(buddyAvatarUrl(picture))
        }
        listOf(null, "", "$google?signature=bad", "$google#fragment", "$url?token=bad",
            google.replace("https:", "http:"), google.replace("lh3.", "proxy."),
            google.replace("lh3.", "user@lh3."), google.replace(".com/", ".com.invalid/"),
            google.replace("/a/", "/account/"), google.replace("/a/", "/a/../a/"),
            google.replace("/a/", "/a/a%2f"), google.replace(".com/", ".com:9090/"),
            google.replace("=s96-c", "=s96-c=extra"), google.replace("/a/", "/a/a%2fb")
        ).forEach { assertNull(accountAvatarUrl(it)) }
    }

    @Test fun accountThumbnailsAreIsolatedEvenWhenTheUrlIsSharedAfterRestart() = runTest {
        val dir = temp.newFolder()
        val photo = "https://lh3.googleusercontent.com/a-/example=s128-c".toHttpUrl()
        var requests = 0
        fun create(owner: String) = ThumbnailCache(
            files = { AvatarFiles(dir, owner = owner) }, validate = ::accountAvatarUrl,
            fetch = { requests++; "photo-$requests" }, encode = { it.toByteArray() },
            decode = { it.decodeToString() }, clock = { now }, dispatcher = StandardTestDispatcher(testScheduler)
        )
        val first = create("one")
        assertEquals("photo-1", first.request(photo).await())
        first.cancel()
        val restored = create("one")
        assertEquals("photo-1", restored.request(photo).await())
        assertEquals(1, requests)
        restored.cancel()
        val other = create("two")
        assertEquals("photo-2", other.request(photo).await())
        assertEquals(2, requests)
        assertNull(other.request("$photo?signature=bad".toHttpUrl()).await())
        assertEquals(2, requests)
        assertEquals(2, dir.listFiles()!!.size)
        assertTrue(dir.listFiles()!!.all { it.name.matches(Regex("""[A-Za-z0-9_-]{43}\.png""")) })
        other.cancel()
        other.purge()
        assertFalse(dir.exists())
    }

    @Test fun rejectsOtherLocationsCredentialsAndPathTricks() {
        val origin = "https://hotfix.cindy.app"
        listOf(
            null, "", "🐈", "cindy://avatar/preset/cindy", "cindy-media://blobs/a.png",
            "http://hotfix.cindy.app$path", "file://$path", "https://127.0.0.1$path",
            "https://hotfix.cindy.app.example.invalid$path", "https://user@hotfix.cindy.app$path",
            "https://hotfix.cindy.app@example.invalid$path", "$origin:8443$path",
            "$origin$path?token=denied", "$origin$path#fragment", "$origin$path\n",
            "$origin/cindy/public/avatar/../avatar/owner/a.png",
            "$origin/cindy/public/avatar/owner%2favatar/a.png",
            "$origin/cindy/public/avatar/owner\\a.png",
            "$origin/cindy/public/avatar/owner/file.svg", "$origin/api/oss/presign-put",
            "$origin/cindy/public/avatar/" + "x".repeat(1024) + "/a.png"
        ).forEach { assertNull(it, buddyAvatarUrl(it)) }
    }

    @Test fun preloadAndVisibleRowsShareDownloadEvenAfterScrollingAway() = runTest {
        val dir = temp.newFolder()
        val finish = CompletableDeferred<Unit>()
        var calls = 0
        val cache = cache(dir) {
            calls++
            finish.await()
            "avatar"
        }
        cache.preload(listOf(null, "🐈", url.toString(), url.toString(), "$url?token=bad"))
        runCurrent()
        assertEquals(1, calls)
        val row = async { cache.request(url).await() }
        runCurrent()
        row.cancelAndJoin()
        val shared = cache.request(url)
        assertTrue(shared.isActive)
        assertSame(shared, cache.request(url))
        finish.complete(Unit)
        assertEquals("avatar", shared.await())
        assertEquals("avatar", cache.peek(url))
        assertNull(cache.request("$url?token=bad".toHttpUrl()).await())
        assertEquals(1, calls)
        cache.cancel()
    }

    @Test fun diskHitSurvivesNewProcessWithoutExtendingItsOriginalExpiry() = runTest {
        val dir = temp.newFolder()
        val first = cache(dir) { "before" }
        assertEquals("before", first.request(url).await())
        first.cancel()
        val file = dir.listFiles()!!.single()
        assertTrue(file.name.matches(Regex("""[A-Za-z0-9_-]{43}\.png""")))
        assertEquals("tiny-before", file.readText())
        now += 86_399_999
        var calls = 0
        val second = cache(dir) { calls++; "after" }
        assertEquals("before", second.request(url).await())
        assertEquals(0, calls)
        now++
        assertNull(second.peek(url))
        assertEquals("after", second.request(url).await())
        assertEquals(1, calls)
        assertEquals("tiny-after", file.readText())
        second.cancel()
    }

    @Test fun accountPhotoRecoveryIsSharedAndThrottled() = runTest {
        var tries = 0
        val cache = cache(temp.newFolder()) { if (++tries == 3) "photo" else null }
        assertNull(cache.request(url, recover = true).await())
        now += 1000
        assertNull(cache.request(url, recover = true).await())
        assertEquals(1, tries)
        now += 600
        val next = cache.request(url, recover = true)
        assertSame(next, cache.request(url, recover = true))
        assertNull(next.await())
        now += 2000
        assertEquals("photo", cache.request(url, recover = true).await())
        assertEquals(url to "photo", cache.profile.value)
        cache.cancel()
        assertNull(cache.profile.value)
    }

    @Test fun accountPhotoDiagnosticReflectsOnlyCurrentRequestWithoutRetainingNetworkDetails() = runTest {
        var tries = 0
        val cache = cache(temp.newFolder()) {
            if (++tries == 1) throw java.net.UnknownHostException("not for diagnostics")
            "photo"
        }
        assertEquals("idle", cache.status(url))
        val first = cache.request(url, recover = true)
        assertEquals("pending", cache.status(url))
        assertNull(first.await())
        assertEquals("dns", cache.status(url))
        now += 2000
        assertEquals("photo", cache.request(url, recover = true).await())
        assertEquals("decoded", cache.status(url))
        cache.cancel()
        assertEquals("idle", cache.status(url))
    }

    @Test fun corruptFilesRefreshAndFailuresBackOffBriefly() = runTest {
        val dir = temp.newFolder()
        AvatarFiles(dir).write(url, "broken".toByteArray(), now)
        var calls = 0
        val cache = cache(dir) { if (++calls == 1) null else "fresh" }
        assertNull(cache.request(url).await())
        now += 29_999
        assertNull(cache.request(url).await())
        assertEquals(1, calls)
        now++
        assertEquals("fresh", cache.request(url).await())
        assertEquals("tiny-fresh", dir.listFiles()!!.single().readText())
        cache.cancel()
    }

    @Test fun fileCountAndByteBudgetEvictOldestFiles() {
        val dir = temp.newFolder()
        val files = AvatarFiles(dir, maxBytes = 10, maxCount = 2)
        fun row(n: Int) = url.newBuilder().removePathSegment(url.pathSize - 1).addPathSegment("pic-$n.png").build()
        for (i in 1..3) files.write(row(i), ByteArray(3), now + 1000L * i)
        now += 4000
        assertEquals(2, dir.listFiles()!!.size)
        assertNull(files.read(row(1), now))
        files.write(row(4), ByteArray(9), now)
        assertEquals(1, dir.listFiles()!!.size)
        assertEquals(9, files.read(row(4), now)!!.bytes.size)
        files.write(row(5), ByteArray(11), now)
        assertNull(files.read(row(5), now))
        assertNull(files.read(row(4), now + 86_400_000L))
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun logoutCancelsDownloadsAndClearsBeforeANewAccountCanRead() = runTest {
        val dir = File(temp.root, "avatars")
        val other = url.newBuilder().removePathSegment(url.pathSize - 1).addPathSegment("b.png").build()
        val finish = CompletableDeferred<Unit>()
        val old = cache(dir) {
            if (it == other) withContext(NonCancellable) { finish.await() }
            "old"
        }
        old.request(url).await()
        val writing = old.request(other)
        runCurrent()
        old.cancel()
        val clearing = launch { old.purge() }
        var calls = 0
        val next = cache(dir, clearing) { calls++; "new" }
        val pending = next.request(url)
        runCurrent()
        assertFalse(pending.isCompleted)
        assertNull(old.peek(url))
        assertNull(old.request(url).await())
        finish.complete(Unit)
        assertEquals("new", pending.await())
        assertTrue(writing.isCancelled)
        assertEquals(1, calls)
        assertEquals("tiny-new", dir.listFiles()!!.single().readText())
        next.cancel()
        next.purge()
        assertFalse(dir.exists())
    }
}
