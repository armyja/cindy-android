package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ComputerFilesTest : LocalizedTest() {
    private suspend fun ComputerFiles.list(path: String) = open(path) as ComputerDirectory

    private fun row(name: String, type: String = "file") = JSONObject()
        .put("type", type).put("name", name).put("relPath", name)

    private class Host : TaskRpc {
        private val owner = Thread.currentThread()
        var active = true
        var result: Any? = JSONArray()
        var statKind = "dir"
        var resolved: String? = null
        var after: (String) -> Unit = {}
        val stats = mutableListOf<String>()
        val listings = mutableListOf<String>()
        val api = ComputerFiles(this) {
            assertSame(owner, Thread.currentThread())
            active
        }

        override suspend fun invoke(channel: String, args: JSONArray): Any? {
            assertEquals(1, args.length())
            val obj = args.getJSONObject(0)
            val reply = when (channel) {
                "fs:stat-path" -> {
                    assertEquals(1, obj.length())
                    val path = obj.getString("path")
                    stats.add(path)
                    JSONObject().put("kind", statKind).put("resolvedPath", resolved ?: path)
                }
                "file-browser:remote-op" -> {
                    assertEquals(4, obj.length())
                    assertEquals("listDir", obj.getString("op"))
                    assertEquals("", obj.getString("relPath"))
                    assertEquals(2000, obj.getInt("maxEntries"))
                    listings.add(obj.getString("workdir"))
                    result
                }
                else -> throw AssertionError("Unexpected RPC")
            }
            after(channel)
            return reply
        }
    }

    @Test fun linkDecodingIsSinglePassAndLiteralNamesArePreserved() {
        assertEquals("/project a/测试+v2", computerLinkPath("/project%20a/%E6%B5%8B%E8%AF%95+v2/"))
        assertEquals("/project%20a", computerPath("/project%20a"))
        assertEquals("/x%20y", computerLinkPath("/x%2520y"))
        assertEquals("/x%20y", computerPath("file:///x%2520y"))
        assertEquals("/release files/sub (2)", computerPath("/release files/sub (2)/"))
        assertEquals("C:\\Docs\\my folder", computerPath("file:///c:/Docs/my%20folder/"))
        assertEquals("C:\\Projects", computerPath("C:\\Projects\\"))
        assertEquals("C:\\", computerPath("c:/"))
        assertEquals("/", computerPath("/"))
        assertEquals("~", computerPath("~/"))
        assertEquals("~/work", computerPath("~\\work"))
    }

    @Test fun invalidDestinationsAndEncodedTraversalNeverReachTransport() = runTest {
        for (raw in listOf("/a%2Fb", "/a%5cb", "/a/%2e%2E", "/%00", "/%0a", "/%ff", "/%foo", "/x?y", "/x#y"))
            assertNull(computerLinkPath(raw))
        val host = Host()
        for (raw in listOf(
            "", "relative", "C:relative", "./child", "~someone/project", "/foo/../bar", "/foo/.", "~/../secret",
            "/a//b", "/a\nb", "/a\u202eb", "/a\u0000b", "/x\\y", "/" + "a".repeat(256), "//server/project",
            "\\\\server\\private", "C:\\app\\..\\other", "C:/nul", "C:/file:stream", "https://example.invalid/folder",
            "file://server/project", "file:////server/project", "file:///x/%2e%2e", "file:///a%5cb",
            "file:///a%2fb", "file:///home#private", "file:///home?param", "content://provider/path"
        )) {
            assertNull(computerPath(raw))
            assertTrue(runCatching { host.api.list(raw) }.exceptionOrNull() is ComputerFilesIssue)
        }
        assertTrue(host.stats.isEmpty())
        assertTrue(host.listings.isEmpty())
    }

    @Test fun oneLevelOnlyUsesDirectoryMetadataAndNeverFollowsSymlinks() = runTest {
        val host = Host()
        host.result = JSONArray()
            .put(row("README.md").put("size", 1234).put("mtimeMs", 1700000000000.75))
            .put(row("link", "directory").put("symlinkTarget", "private"))
            .put(row("Beta", "directory").put("size", 0))
            .put(row("a%20b", "directory").put("mtimeMs", 10))
        assertTrue(host.stats.isEmpty())
        val folder = host.api.list("file:///project/")
        assertEquals("/project", folder.path)
        assertEquals("/", folder.parent)
        assertFalse(folder.truncated)
        assertEquals(listOf("a%20b", "Beta", "link", "README.md"), folder.entries.map { it.name })
        assertEquals(ComputerFileKind.DIRECTORY, folder.entries[0].kind)
        assertNull(folder.entries[1].size)
        assertEquals(ComputerFileKind.SYMLINK, folder.entries[2].kind)
        assertEquals(ComputerFileKind.FILE, folder.entries[3].kind)
        assertEquals(1234L, folder.entries[3].size ?: -1L)
        assertEquals(1700000000000L, folder.entries[3].mtimeMs ?: -1L)
        assertFalse(folder.toString().contains("project"))
        assertFalse(folder.entries.toString().contains("README"))
        assertEquals(listOf("/project"), host.stats)
        assertEquals(host.stats, host.listings)
        host.result = JSONArray()
        val child = host.api.list(folder.entries[0].path)
        assertTrue(child.entries.isEmpty())
        assertEquals(folder.path, child.parent)
        assertEquals(listOf("/project", "/project/a%20b"), host.listings)
    }

    @Test fun desktopResolvesHomeAndDriveRootsHaveNoParent() = runTest {
        val host = Host()
        host.result = JSONArray().put(row("docs", "directory"))
        host.resolved = "/users/demo/work"
        assertEquals("/users/demo/work/docs", host.api.list("~/work").entries.single().path)
        assertEquals(listOf("~/work"), host.stats)
        assertEquals(listOf("/users/demo/work"), host.listings)
        host.resolved = null
        assertNull(host.api.list("/").parent)
        val drive = host.api.list("D:/")
        assertNull(drive.parent)
        assertEquals("D:\\docs", drive.entries.single().path)
        assertEquals("D:\\", host.api.list("D:/docs").parent)
    }

    @Test fun aMissingPathFileOrMismatchedDirectoryDoesNotTriggerListing() = runTest {
        val host = Host()
        for (kind in listOf("missing", "file", "unknown")) {
            host.statKind = kind
            assertTrue(runCatching { host.api.list("/project") }.exceptionOrNull() is ComputerFilesIssue)
        }
        host.statKind = "dir"
        host.resolved = "/other"
        for (path in listOf("/project", "~/project"))
            assertTrue(runCatching { host.api.list(path) }.exceptionOrNull() is ComputerFilesIssue)
        assertTrue(host.listings.isEmpty())
    }

    private class PreviewHost : TaskRpc {
        val ops = mutableListOf<String>()
        var active = true
        var size = 7L
        var after: (String) -> Unit = {}
        val document = JSONObject().put("content", "# Hello")
        val thumb = JSONObject().put("dataBase64", "UklGRgAAAABXRUJQ").put("mimeType", "image/webp")
        val api = ComputerFiles(this) { active }
        override suspend fun invoke(channel: String, args: JSONArray): Any {
            val req = args.getJSONObject(0)
            if (channel == "fs:stat-path") {
                return JSONObject().put("kind", "file").put("resolvedPath", req.getString("path"))
            }
            assertEquals("file-browser:remote-op", channel)
            val name = req.getString("relPath")
            val op = req.getString("op")
            ops.add(op + "|" + req.getString("workdir") + "|" + name)
            val result = when (op) {
                "stat" -> JSONObject().put("type", "file").put("relPath", name).put("size", size).put("mtimeMs", 123)
                "readFile" -> JSONObject().put("ok", true).put("data", document.put("relPath", name)
                    .put("mtimeMs", 123).put("size", size))
                "thumbnail" -> thumb.put("ok", true).put("size", size).put("mtimeMs", 123)
                else -> error("unexpected operation")
            }
            after(op)
            return result
        }
    }

    @Test fun openTextAndPictureOnlyFromTheVerifiedParent() = runTest {
        val host = PreviewHost()
        val md = host.api.open("file:///some%20folder/AGENTS.md") as ComputerPreview
        assertEquals("# Hello", md.file.bytes.decodeToString())
        assertEquals("text/markdown", md.file.mime)
        assertFalse(md.toString().contains("AGENTS"))
        assertEquals(listOf("stat|/some folder|AGENTS.md", "readFile|/some folder|AGENTS.md"), host.ops)
        assertEquals("text/plain", (host.api.open("/hello.txt") as ComputerPreview).file.mime)
        assertEquals("readFile|/|hello.txt", host.ops.last())
        val image = host.api.open("D:/Test.PNG") as ComputerPreview
        assertEquals("image/webp", image.file.mime)
        assertEquals("thumbnail|D:\\|Test.PNG", host.ops.last())
        assertFalse(ComputerFile("link.md", "/link.md", ComputerFileKind.SYMLINK).canPreview())
    }

    @Test fun rejectOversizeChangedPathsInvalidFormatAndStalePreviews() = runTest {
        val host = PreviewHost()
        suspend fun rejects(path: String) {
            assertTrue(runCatching { host.api.open(path) }.exceptionOrNull() is ComputerFilesIssue)
        }
        rejects("/test.apk")
        assertTrue(host.ops.isEmpty())
        host.size = 262145
        rejects("/demo.md")
        assertEquals(listOf("stat|/|demo.md"), host.ops)
        host.size = 7
        for (key in listOf("truncated", "notUtf8", "contentEncoding", "resolvedPath")) {
            host.document.put(key, if (key == "resolvedPath") "other.md" else true)
            rejects("/demo.md")
            host.document.remove(key)
        }
        host.thumb.put("dataBase64", "malformed")
        rejects("/photo.jpeg")
        host.after = { if (it == "stat") host.active = false }
        rejects("/demo.md")
        assertEquals("stat|/|demo.md", host.ops.last())
        host.active = true
        host.after = { if (it == "readFile") host.active = false }
        rejects("/doc.txt")
    }

    @Test fun malformedRowsDuplicatesAndEscapingChildNamesCannotCreateLinks() = runTest {
        val host = Host()
        host.result = JSONArray().put(row("safe").put("size", -1).put("mtimeMs", "not a date"))
            .put(row("..", "directory")).put(row("a/b")).put(row("a\\b")).put(row("hidden\u202E"))
            .put(row("child", "directory").put("relPath", "../outside"))
            .put(row("duplicate", "directory")).put(row("duplicate")).put(row("unknown", "unknown"))
        val folder = host.api.list("/project")
        assertTrue(folder.truncated)
        assertEquals(ComputerFile("safe", "/project/safe", ComputerFileKind.FILE), folder.entries.single())
        for (bad in listOf(null, JSONObject(), JSONArray().put(row("../unsafe")))) {
            host.result = bad
            assertTrue(runCatching { host.api.list("/project") }.exceptionOrNull() is ComputerFilesIssue)
        }
    }

    @Test fun oversizedAndFailedResponsesAreBoundedAndNeverLeakTransportDetails() = runTest {
        val host = Host()
        host.result = JSONArray().apply { repeat(2001) { put(row("entry-$it")) } }
        val folder = host.api.list("/large")
        assertTrue(folder.truncated)
        assertEquals(2000, folder.entries.size)
        for ((error, message) in listOf(
            IOException("private details") to R.string.computer_files_failed,
            LinkError("PERMISSION_DENIED", "private details") to R.string.computer_files_denied,
            LinkError("REMOTE_ERROR", "DIRECTORY_TOO_LARGE") to R.string.computer_files_large
        )) {
            host.after = { throw error }
            val problem = runCatching { host.api.list("/private") }.exceptionOrNull()
            assertTrue(problem is ComputerFilesIssue)
            assertEquals(tr(message), problem?.message)
        }
    }

    @Test fun cancellationAndDeviceChangesDiscardResultsAndPreventFurtherReads() = runTest {
        val host = Host()
        host.active = false
        assertTrue(runCatching { host.api.list("/demo") }.exceptionOrNull() is ComputerFilesIssue)
        assertTrue(host.stats.isEmpty())
        for (step in listOf("fs:stat-path", "file-browser:remote-op")) {
            host.active = true
            host.after = { if (it == step) host.active = false }
            val issue = runCatching { host.api.list("/demo") }.exceptionOrNull()
            assertEquals(tr(R.string.computer_files_stale), issue?.message)
        }
        assertEquals(1, host.listings.size)
        host.active = true
        host.after = { throw CancellationException() }
        assertTrue(runCatching { host.api.list("/demo") }.exceptionOrNull() is CancellationException)
    }
}
