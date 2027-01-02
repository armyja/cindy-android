package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WindowsLinkPreviewTest : LocalizedTest() {
    @Test fun windowsDestinationsAndBarePathsUseOneCanonicalTarget() {
        val expected = "D:\\项目 文件\\run.ps1"
        for (link in listOf("/D:/项目 文件/run.ps1:12:3", "/d:\\项目 文件\\run.ps1#L12",
            "file:///D:/项目%20文件/run.ps1", "file://D:/项目%20文件/run.ps1",
            "FILE://LOCALHOST/d:/项目 文件/run.ps1", "file:////D:/项目 文件/run.ps1")) {
            assertEquals(link, expected, chatPath(link, "C:\\Work"))
            assertEquals(link, expected, chatPath(link, null))
        }
        assertEquals("D:\\", chatPath("/d:/", "C:/work"))
        assertEquals("/D:/tmp/x.ps1", computerLinkPath("/D:/tmp/x.ps1", "/work"))
        assertEquals("/D:/tmp/x.ps1", computerPath("/D:/tmp/x.ps1"))
        assertNull(chatPath("/D:/tmp/x.ps1", "/work"))
        val plain = "参考 /D:/项目 文件/run.ps1:12:3，或 /D:\\项目 文件\\run.ps1#L12"
        val paths = PathSpans("C:\\Work")
        paths.prose(plain, 0, plain.length, 0)
        assertEquals(listOf(expected, expected), paths.spans.map { it.path })
        assertEquals("/D:/项目 文件/run.ps1:12:3", paths.spans.first().let { plain.substring(it.start, it.end) })
    }

    @Test fun invalidAuthoritiesAndAmbiguousDestinationsNeverBecomeChatLinks() {
        for (raw in listOf("file://server/share/x.bat", "file://localhost.evil/D:/x.cmd",
            "file://user@localhost/D:/x.ps1", "file://localhost//server/share/x.ps1", "file://localhost//D:/x.ps1",
            "file:////server/share/x.cmd", "file://D:/x%2fy.cmd", "file://D:/a%5cb.cmd",
            "file://D:/x.cmd?z", "/D:/%2e%2e/a.ps1", "/D:/%252e%252e/a.ps1",
            "/D:/x.ps1:stream", "/D:/Windows/x.cmd", "/D:/CON.ps1", "/D:/.ssh/x.ps1",
            "/D:/.env", "/D:/a\u0000b.ps1", "content://localhost/D:/file.cmd")) {
            assertNull(raw, chatPath(raw, "D:/work"))
        }
    }

    @Test fun scriptsUseVerifiedTextReadsAndSensitiveOrUnknownFilesNeverRead() = runTest {
        val reads = mutableListOf<String>()
        val files = ComputerFiles(TaskRpc { channel, args ->
            val req = args.getJSONObject(0)
            if (channel == "fs:stat-path") {
                JSONObject().put("kind", "file").put("resolvedPath", req.getString("path"))
            } else {
                assertEquals("file-browser:remote-op", channel)
                assertEquals("D:\\Demo", req.getString("workdir"))
                val name = req.getString("relPath")
                val data = JSONObject().put("type", "file").put("relPath", name).put("size", 4).put("mtimeMs", 1)
                when (req.getString("op")) {
                    "stat" -> data
                    "readFile" -> {
                        reads.add(name)
                        JSONObject().put("ok", true).put("data", data.put("content", "demo"))
                    }
                    else -> error("Unexpected remote operation")
                }
            }
        }) { true }
        val names = listOf("run.PS1", "module.psm1", "run.cmd", "run.bat", "log.jsonl", "a.jsonc",
            "app.ini", "app.conf", "app.properties", "proj.sln", "app.csproj", "Makefile", "Dockerfile")
        for (name in names) {
            val path = requireNotNull(chatPath("/D:/Demo/$name", "D:/work"))
            val result = files.open(path) as ComputerPreview
            assertEquals("text/plain", result.file.mime)
            assertEquals("demo", result.file.bytes.decodeToString())
        }
        for (path in listOf("D:/Demo/binary.apk", "D:/Windows/x.ps1", "D:/Demo/.ssh/config.ini", "D:/Demo/.env.json")) {
            assertTrue(runCatching { files.open(path) }.exceptionOrNull() is ComputerFilesIssue)
        }
        assertEquals(names, reads)
    }
}
