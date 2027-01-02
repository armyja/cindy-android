package dev.armyja.cindylite.benchmark

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import dev.armyja.cindylite.tasks.ComputerFiles
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.TaskRpc
import dev.armyja.cindylite.ui.ChatScreen
import dev.armyja.cindylite.ui.ComputerFolder
import dev.armyja.cindylite.ui.LocalOpenFolder
import dev.armyja.cindylite.ui.LocalTaskPaths
import dev.armyja.cindylite.ui.TaskPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.UUID

@Composable
internal fun OfflinePaths(back: () -> Unit) {
    val rows = remember {
        listOf(
            Message("u", "user", "Readme.md", 1L),
            Message("a", "assistant", "查看 [文件目录](</demo/>)", 2L),
            Message("b", "assistant", "**说明 `./Readme.md:12:3`**", 3L),
            Message("c", "assistant", "missing.txt", 4L),
            Message("d", "assistant", "```\n/demo/Readme.md\n```", 5L),
            Message("e", "assistant", "[预览文档](manual.pdf)", 6L),
            Message("f", "assistant", "/demo/clip.mp4", 7L)
        )
    }
    OfflinePathScope {
        ChatScreen(Task("demo", "本机路径", "/demo", "codex", "", 1L, false, ""), rows, "", "",
            true, false, false, false, {}, back, {}, {}, {}, {}, readOnly = true)
    }
}

@Composable
internal fun OfflinePathScope(content: @Composable () -> Unit) {
    val directory = LocalContext.current.cacheDir
    val files = remember { ComputerFiles(PathHost(directory)) { true } }
    var path by remember { mutableStateOf<String?>(null) }
    CompositionLocalProvider(LocalTaskPaths provides remember { TaskPaths("/demo", files) },
        LocalOpenFolder provides { path = it }, content = content)
    path?.let {
        ComputerFolder("Desktop", it, files::open, transfer = { file, video ->
            { output, report -> files.transfer(file, video, output, report) }
        }) { path = null }
    }
}

/** A strict, local fixture. Generate the video only on an explicit open. */
private class PathHost(private val directory: File) : TaskRpc {
    private val id = UUID.randomUUID().toString()
    private val text = "# 测试文档\n\n本机路径已验证"
    private var bytes = ByteArray(0)
    private val names = listOf("Readme.md", "clip.mp4", "manual.pdf")
    override suspend fun invoke(channel: String, args: JSONArray): Any {
        val request = args.getJSONObject(0)
        delay(40)
        if (channel == "fs:stat-path") {
            val path = request.getString("path")
            val kind = when {
                path == "/demo" -> "dir"
                path.removePrefix("/demo/") in names -> "file"
                else -> "missing"
            }
            return JSONObject().put("kind", kind).put("resolvedPath", path)
        }
        if (channel == "device-link:file-peer") {
            return when (request.getString("action")) {
                "caps" -> JSONObject().put("version", 1).put("streamTransport", true)
                "stream-open" -> JSONObject().put("connection", id)
                "open" -> JSONObject().put("ticket", id).put("size", bytes.size).put("mimeType", "video/mp4")
                "stream-read" -> {
                    val start = request.getInt("offset")
                    val end = minOf(bytes.size, start + request.getInt("maxBytes"))
                    Base64.getEncoder().encodeToString(bytes.copyOfRange(start, end))
                }
                "close" -> JSONObject()
                else -> error("Unknown action")
            }
        }
        check(channel == "file-browser:remote-op" && request.getString("workdir") == "/demo")
        val name = request.getString("relPath")
        val op = request.getString("op")
        if (op == "listDir") return JSONArray(names.map {
            JSONObject().put("name", it).put("type", "file").put("relPath", it)
        })
        check(name in names)
        if (name == "clip.mp4" && bytes.isEmpty()) bytes = withContext(Dispatchers.IO) {
            val sample = File.createTempFile("video-", ".mp4", directory)
            try { encode(sample, 256, 144); sample.readBytes() } finally { sample.delete() }
        }
        val size = if (name == "clip.mp4") bytes.size else text.toByteArray().size
        val meta = JSONObject().put("size", size).put("mtimeMs", 2L)
        return when (op) {
            "stat" -> meta.put("type", "file").put("relPath", name)
            "readFile" -> JSONObject().put("ok", true).put("data", meta.put("relPath", name).put("content", text))
            "fileUrl" -> meta.put("ok", true).put("url",
                "xdt-file://open?path=%2Fdemo%2F$name&baseDir=%2Fdemo&maxBytes=$size")
            else -> error("Unexpected file operation")
        }
    }
}
