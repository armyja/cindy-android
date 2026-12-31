package dev.armyja.cindylite.ui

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

    // Replace Android bitmap I/O with a deterministic codec. No host or credentials are used.
    private fun TestScope.cache(dir: File, prior: Job? = null, fetch: suspend (HttpUrl) -> String?) =
        ThumbnailCache(files = { AvatarFiles(dir) }, fetch = fetch,
            encode = { "tiny-$it".toByteArray() },
            decode = { it.decodeToString().takeIf { text -> text.startsWith("tiny-") }?.removePrefix("tiny-") },
            previous = prior, clock = { now }, dispatcher = StandardTestDispatcher(testScheduler))

    @Test fun onlyPublicGlobalImageObjectsPass() {
        listOf("hotfix", "oss").forEach { host ->
            val input = "https://$host.cindy.app$path"
            assertEquals(input, buddyAvatarUrl(input)?.toString())
        }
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
