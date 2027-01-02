package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatPathsTest : LocalizedTest() {
    @Test fun collidingPathsDoNotBlockOneAnotherAndDuplicatesStillShareARead() = runTest {
        val slow = "/Aa.kt"
        val fast = "/BB.kt"
        assertEquals(slow.hashCode(), fast.hashCode())
        val visited = mutableListOf<String>()
        val first = CompletableDeferred<Unit>()
        val checks = PathChecks({ true }, { path ->
            visited.add(path)
            if (path == slow) first.await()
            true
        })
        val jobs = List(5) { async { checks.check(slow) } }
        testScheduler.runCurrent()
        assertTrue(withTimeout(100) { checks.check(fast) })
        first.complete(Unit)
        assertTrue(jobs.awaitAll().all { it })
        assertEquals(listOf(slow, fast), visited)
    }

    @Test fun remoteSyntaxAndAnchorsAreNormalizedWithoutPhoneFileApis() {
        val cases = mapOf(
            "/demo/a.mp4" to "/demo/a.mp4",
            "~" to "~",
            "~/work/" to "~/work",
            "/demo/空 格/说明.md#L42C5-L44C7" to "/demo/空 格/说明.md",
            "file:///tmp/x%20y.mov" to "/tmp/x y.mov",
            "file:///C:/Demo%20A/一.mp4" to "C:\\Demo A\\一.mp4",
            "c:\\Work\\Docs\\main.kt:12:3" to "C:\\Work\\Docs\\main.kt",
            "xdt-file://open?path=%2Ftmp%2Fx%20y.pdf" to "/tmp/x y.pdf",
            "xdt-file:///tmp/chapter%231.md" to "/tmp/chapter#1.md",
            "xdt-file:///D:/site/demo.html" to "D:\\site\\demo.html",
            "xdt-file://open?path=C%3A%5Csite%5Ca.mp4" to "C:\\site\\a.mp4"
        )
        for ((raw, expected) in cases) assertEquals(raw, expected, chatPath(raw, null))
        assertEquals("/a/b/a.md", chatPath("a.md", "/a/b"))
        assertEquals("/a/c.txt", chatPath("../c.txt#L24", "/a/b"))
        assertEquals("/a/b/docs", chatPath("docs/", "/a/b/"))
        assertEquals("/a/b/文件夹/test.kt", chatPath("文件夹/test.kt:12", "/a/b/"))
        assertEquals("D:\\demo\\a.txt", chatPath("./sub/../a.txt", "d:\\demo"))
        assertEquals("D:\\sub\\文档", chatPath("..\\sub\\文档\\", "d:\\demo"))
    }

    @Test fun rejectsUnboundEscapingSensitiveOrAmbiguousPaths() {
        assertNull(chatPath("README.md", null))
        for (raw in listOf(
            "https://example.org/help.md", "ftp://example.org/data.csv", "file://server/share/a.md",
            "mailto:abc@example.org", "a@example.org", "example.com", "www.example.org/a.md", "127.0.0.1",
            "1.0.0", "word", "file:///foo%2fbar", "file:///a%00.pdf", "file:///a%252fb.pdf",
            "xdt-file://open?path=demo.md", "xdt-file://other/file.txt", "xdt-file://open?path=/a&path=/b",
            "xdt-file://open?path=/a&sessionId=a&remoteHostId=b&workdir=/",
            "C:\\Windows\\secret.txt", "C:\\Docs\\NUL", "C:/Docs/a.txt:stream", "X:a.txt",
            "\\\\share\\private", "//share/private", "a%2f..%2Fb.txt", "/a/../b", "../../../a.txt",
            "%2e%2e/a.txt", "/etc/passwd", "~/.ssh/config", "/tmp/.env", "./.env", "/tmp/\u202eabc.txt",
            "/tmp/a.pdf?x=1", "foo/bar", "a.md#oops", "/tmp/" + "x".repeat(256)
        )) assertNull(raw, chatPath(raw, "/demo"))
    }

    @Test fun scannerRetainsOffsetsAndHandlesSpacesAndPunctuation() {
        val source = "查看：/demo/Release Files/报告.md，C:\\Demo\\x.mp4:4:2。另见：'~/My Book/a.pdf'、src/a.kt#L12，docs/ 和 README.md。"
        val scan = PathSpans("/work")
        scan.prose(source, 0, source.length, 0)
        assertEquals(listOf("/demo/Release Files/报告.md", "C:\\Demo\\x.mp4", "~/My Book/a.pdf",
            "/work/src/a.kt", "/work/docs", "/work/README.md"), scan.spans.map { it.path })
        assertEquals("C:\\Demo\\x.mp4:4:2", scan.spans[1].let { source.substring(it.start, it.end) })
        assertEquals("src/a.kt#L12", scan.spans[3].let { source.substring(it.start, it.end) })
        assertFalse(scan.spans.toString().contains("Release"))
    }

    @Test fun noSubstringsOfUrlsAndBoundedWorkOnDenseInputs() {
        val paths = PathSpans("/work")
        val plain = "普通文字 https://example.org/img.png ftp://example.org/a.md www.example.org/ref.txt v3.2.1 / 和 //server/a.txt"
        paths.prose(plain, 0, plain.length, 0)
        assertTrue(paths.spans.isEmpty())
        val input = (1..2000).joinToString(" ") { "/demo/$it.mp4" }
        paths.prose(input, 0, input.length, 0)
        assertEquals(16, paths.spans.size)
    }

    @Test fun visibleReadsCoalesceAndNeverExceedTwoInflight() = runTest {
        var count = 0
        var active = 0
        var peak = 0
        val checks = PathChecks({ true }, {
            count++
            peak = maxOf(peak, ++active)
            delay(40)
            active--
            true
        })
        assertTrue(List(120) { async { checks.check("/a/${it % 8}.mp4") } }.awaitAll().all { it })
        assertEquals(8, count)
        assertEquals(2, peak)
    }

    @Test fun missingDeniedAndTimedOutChecksAreCachedBrieflyAndNeverTriggerPreview() = runTest {
        var calls = 0
        var clock = 0L
        val files = ComputerFiles(TaskRpc { channel, args ->
            assertEquals("fs:stat-path", channel)
            calls++
            val path = args.getJSONObject(0).getString("path")
            when (path) {
                "/denied" -> error("denied")
                "/slow" -> delay(5_000)
            }
            JSONObject().put("kind", when (path) {
                "/file" -> "file"
                "/folder" -> "dir"
                else -> "missing"
            }).put("resolvedPath", path)
        }) { true }
        val checks = PathChecks(files::active, files::exists) { clock }
        repeat(3) {
            assertTrue(checks.check("/file"))
            assertTrue(checks.check("/folder"))
            assertFalse(checks.check("/denied"))
            assertFalse(checks.check("/slow"))
            assertFalse(checks.check("/absent"))
        }
        assertEquals(5, calls)
        clock = 10_001
        assertNull(checks.cached("/denied"))
        assertEquals(true, checks.cached("/file"))
        clock = 60_001
        assertNull(checks.cached("/file"))
    }

    @Test fun cancellationAndVisitChangeNeverPublishOldResults() = runTest {
        var current = true
        val started = CompletableDeferred<Unit>()
        val checks = PathChecks({ current }, { started.complete(Unit); delay(25); true })
        val job = launch { checks.check("/first") }
        started.await()
        job.cancelAndJoin()
        assertNull(checks.cached("/first"))
        val second = async(start = CoroutineStart.UNDISPATCHED) { checks.check("/second") }
        current = false
        assertFalse(second.await())
        current = true
        assertNull(checks.cached("/second"))
        assertTrue(checks.check("/second"))
        current = false
        assertNull(checks.cached("/second"))
    }

    @Test fun offscreenOrScrollingRowsDoNotStartRequestsEvenAfterWaitingForAPermit() = runTest {
        var visible = false
        val calls = mutableListOf<String>()
        val checks = PathChecks({ true }, { calls.add(it); delay(100); true })
        assertFalse(checks.check("/hidden") { visible })
        visible = true
        val jobs = List(16) { i ->
            async(start = CoroutineStart.UNDISPATCHED) { checks.check("/$i") { visible } }
        }
        assertEquals(2, calls.size)
        visible = false
        jobs.awaitAll()
        assertEquals(2, calls.size)
        assertNull(checks.cached("/hidden"))
        assertNull(checks.cached("/15"))
    }

    @Test fun boundedLruAndIsolationBetweenVisits() = runTest {
        val first = PathChecks({ true }, { true })
        repeat(128) { assertTrue(first.check("/$it")) }
        assertTrue(first.check("/0"))
        assertTrue(first.check("/128"))
        assertNull(first.cached("/1"))
        assertEquals(true, first.cached("/0"))
        assertNull(PathChecks({ true }, { false }).cached("/0"))
    }
}
