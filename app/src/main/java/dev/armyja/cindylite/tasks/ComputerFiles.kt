package dev.armyja.cindylite.tasks

import androidx.annotation.StringRes
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.URLDecoder
import java.util.Base64

internal enum class ComputerFileKind { DIRECTORY, FILE, SYMLINK }

internal data class ComputerFile(
    val name: String,
    val path: String,
    val kind: ComputerFileKind,
    val size: Long? = null,
    val mtimeMs: Long? = null
) {
    override fun toString() = "ComputerFile(redacted)"
}

internal sealed interface ComputerLocation { val path: String }

internal data class ComputerDirectory(
    override val path: String,
    val parent: String?,
    val entries: List<ComputerFile>,
    val truncated: Boolean = false
) : ComputerLocation {
    override fun toString() = "ComputerDirectory(redacted)"
}

internal class ComputerPreview(override val path: String, val file: TaskAttachment) : ComputerLocation
internal class ComputerBinary(
    override val path: String,
    val name: String,
    val size: Long,
    val modified: Number?,
    val playable: Boolean
) : ComputerLocation

internal class ComputerFilesIssue(@StringRes id: Int, val retryable: Boolean = true) : IOException(tr(id))

private const val TEXT_LIMIT = 256 * 1024
private const val THUMB_LIMIT = 512 * 1024
private val markdown = setOf("md", "markdown", "mkd", "mdown")
private val images = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heif", "heic", "avif")
private val playable = setOf("mp4", "m4v", "mov", "3gp", "webm", "mkv")
private val downloadable = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp",
    "rtf", "epub", "pages", "numbers", "key", "zip", "7z", "tar", "gz")
private val documents = setOf("txt", "log", "json", "csv", "xml", "yaml", "yml", "toml", "diff", "patch",
    "js", "jsx", "ts", "tsx", "html", "css", "java", "kt", "kts", "swift", "py", "go", "rs", "c", "cpp", "h", "sh",
    "ps1", "psm1", "psd1", "bat", "cmd", "bash", "zsh", "fish", "jsonl", "jsonc", "json5", "ndjson",
    "ini", "conf", "cfg", "properties", "gradle", "cmake", "sql", "sln", "csproj", "fsproj", "vbproj",
    "cs", "fs", "vb", "props", "targets", "xaml", "config", "hpp", "cc", "mjs", "cjs", "tsv")
private val textNames = setOf("dockerfile", "makefile", "gnumakefile", "cmakelists.txt", "gemfile", "rakefile")

private fun fileType(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
    in markdown -> "text/markdown"
    in images -> "image/webp"
    in documents -> "text/plain"
    in playable -> "video"
    in downloadable -> "download"
    else -> when {
        name.lowercase() in textNames -> "text/plain"
        isVideoFile(name) -> "download"
        else -> null
    }
}

internal fun ComputerFile.canPreview() = kind == ComputerFileKind.FILE && fileType(name) != null

private const val MAX_ENTRIES = 2000
private const val MAX_PATH = 4096
private val unsafeChars = Regex("""[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}\uFFFD]""")
private val escapedSeparator = Regex("""(?i)%(?:2f|5c)""")
private val drive = Regex("""^[A-Za-z]:[/\\]""")
private val windowsDevice = Regex("""(?i)^(?:CON|NUL|AUX|PRN|COM[1-9]|LPT[1-9])(?:\..*)?$""")

private fun segment(name: String, windows: Boolean): Boolean =
    name.length in 1..255 && name != "." && name != ".." && !unsafeChars.containsMatchIn(name) &&
        '/' !in name && '\\' !in name && (!windows || (
            !name.endsWith('.') && !name.endsWith(' ') && !windowsDevice.matches(name) &&
                name.none { it in "<>:\"|?*" }))

internal fun decodePath(raw: String): String? {
    if (raw.length > MAX_PATH * 3 || '?' in raw || '#' in raw || escapedSeparator.containsMatchIn(raw)) return null
    if ('%' !in raw) return raw
    return try {
        URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** Decode Markdown destinations once. Names returned by the computer are always literal. */
internal fun computerLinkPath(raw: String, workdir: String? = null): String? {
    if (raw.startsWith("file://", ignoreCase = true)) return computerPath(raw)
    if (!raw.startsWith('/') && !raw.startsWith('~') && !drive.containsMatchIn(raw)) return null
    val path = decodePath(raw) ?: return null
    // Interpret /D:/ only in links. A POSIX host may have a literal directory named D:.
    val windows = workdir == null || drive.containsMatchIn(workdir)
    return literalPath(if (windows && path.startsWith('/') && drive.containsMatchIn(path.drop(1))) path.drop(1) else path)
}

internal fun computerPath(raw: String): String? {
    if (!raw.startsWith("file://", ignoreCase = true)) return literalPath(raw)
    val suffix = raw.drop("file://".length)
    // Only a literal localhost or a drive letter may occupy the authority position.
    val target = when {
        suffix.startsWith("localhost/", ignoreCase = true) ->
            suffix.drop("localhost".length).takeUnless { it.startsWith("//") } ?: return null
        suffix.startsWith('/') || drive.containsMatchIn(suffix) -> suffix
        else -> return null
    }
    val path = decodePath(target) ?: return null
    val local = when {
        path.startsWith("//") && drive.containsMatchIn(path.drop(2)) -> path.drop(2)
        path.startsWith('/') && drive.containsMatchIn(path.drop(1)) -> path.drop(1)
        else -> path
    }
    return literalPath(local)
}

// Resolve the computer's syntax, never java.io.File on the phone. Paths with an authority,
// a relative base or traversal components cannot become directory requests.
private fun literalPath(raw: String): String? {
    if (raw.length !in 1..MAX_PATH) return null
    val windows = drive.containsMatchIn(raw)
    val home = raw == "~" || raw.startsWith("~/") || raw.startsWith("~\\")
    val root = when {
        windows -> raw[0].uppercaseChar() + ":\\"
        home -> "~/"
        raw.startsWith('/') -> "/"
        else -> return null
    }
    val rest = raw.drop(root.length).let { if (windows || home) it.replace('\\', '/') else it }
    if (rest.startsWith('/') || "//" in rest) return null
    if (rest.isEmpty()) return if (home) "~" else root
    val parts = rest.removeSuffix("/").split('/')
    if (parts.any { !segment(it, windows || home) }) return null
    return root + parts.joinToString(if (windows) "\\" else "/")
}

private fun invalidResult(): Nothing = throw ComputerFilesIssue(R.string.computer_files_invalid_result)

private fun checkedPath(requested: String, stat: JSONObject): String {
    when (stat.opt("kind")) {
        "missing" -> throw ComputerFilesIssue(R.string.computer_files_missing)
        "file", "dir" -> Unit
        else -> invalidResult()
    }
    val path = stat.string("resolvedPath")?.let(::literalPath) ?: invalidResult()
    if (path.startsWith('~')) invalidResult()
    if (requested.startsWith('~')) {
        if (!path.replace('\\', '/').endsWith(requested.drop(1))) invalidResult()
    } else if (requested != path) invalidResult()
    return path
}

private suspend fun directory(path: String, rows: JSONArray): ComputerDirectory {
    val windows = drive.containsMatchIn(path)
    val sep = if (windows) '\\' else '/'
    val prefix = path.removeSuffix(sep.toString())
    val parent = if (path.endsWith(sep)) null else
        path.substring(0, path.lastIndexOf(sep).coerceAtLeast(if (windows) 3 else 1))
    val files = mutableMapOf<String, ComputerFile>()
    val seen = hashSetOf<String>()
    for (i in 0 until minOf(rows.length(), MAX_ENTRIES)) {
        if (i % 64 == 0) currentCoroutineContext().ensureActive()
        val row = rows.optJSONObject(i) ?: continue
        val name = row.string("name") ?: continue
        if (!segment(name, windows) || row.opt("relPath") != name ||
            prefix.length + 1 + name.length > MAX_PATH) continue
        val key = if (windows) name.lowercase() else name
        if (!seen.add(key)) {
            files.remove(key)
            continue
        }
        val kind = when {
            !row.isNull("symlinkTarget") -> ComputerFileKind.SYMLINK
            row.opt("type") == "directory" -> ComputerFileKind.DIRECTORY
            row.opt("type") == "file" -> ComputerFileKind.FILE
            else -> continue
        }
        val size = (row.opt("size") as? Number)?.let { n ->
            n.toLong().takeIf { kind == ComputerFileKind.FILE && it in 0L..9007199254740991L && n.toDouble() == it.toDouble() }
        }
        val modified = (row.opt("mtimeMs") as? Number)?.toDouble()?.takeIf { it in 0.0..253402300799999.0 }?.toLong()
        files[key] = ComputerFile(name, prefix + sep + name, kind, size, modified)
    }
    if (files.isEmpty() && rows.length() > 0) invalidResult()
    val sorted = files.values.sortedWith(compareBy<ComputerFile> { it.kind != ComputerFileKind.DIRECTORY }
        .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.name })
    return ComputerDirectory(path, parent, sorted, sorted.size < rows.length())
}

/** Probe only metadata. List, preview and transfer are explicit user actions. */
internal class ComputerFiles(
    private val rpc: TaskRpc,
    private val current: () -> Boolean
) {
    fun active() = current()

    private suspend fun checkCurrent() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw ComputerFilesIssue(R.string.computer_files_stale)
    }

    private suspend fun statPath(requested: String): Pair<String, Boolean> {
        if (computerPath(requested) != requested) throw ComputerFilesIssue(R.string.computer_files_invalid_path)
        checkCurrent()
        val stat = rpc.invoke("fs:stat-path", JSONArray().put(JSONObject().put("path", requested)))
        checkCurrent()
        val path = checkedPath(requested, stat as? JSONObject ?: invalidResult())
        return path to (stat.opt("kind") == "file")
    }

    suspend fun exists(path: String): Boolean {
        val (root, file) = statPath(path)
        return !file || root.allowedPath()
    }

    suspend fun open(path: String): ComputerLocation {
        val requested = computerPath(path) ?: throw ComputerFilesIssue(R.string.computer_files_invalid_path)
        try {
            val (root, file) = statPath(requested)
            if (file) return preview(root)
            val request = JSONObject().put("op", "listDir").put("workdir", root)
                .put("relPath", "").put("maxEntries", MAX_ENTRIES)
            val result = rpc.invoke("file-browser:remote-op", JSONArray().put(request))
            checkCurrent()
            val rows = result as? JSONArray ?: invalidResult()
            val folder = withContext(Dispatchers.Default) { directory(root, rows) }
            checkCurrent()
            return folder
        } catch (e: CancellationException) {
            throw e
        } catch (e: ComputerFilesIssue) {
            throw e
        } catch (e: Exception) {
            checkCurrent()
            val code = (e as? LinkError)?.code
            val reason = when {
                code == "PAYLOAD_TOO_LARGE" || code == "DIRECTORY_TOO_LARGE" ||
                    e.message?.contains("DIRECTORY_TOO_LARGE") == true -> R.string.computer_files_large
                code in setOf("ACCESS_REVOKED", "DEVICE_REVOKED", "PERMISSION_DENIED", "REMOTE_DISABLED") ->
                    R.string.computer_files_denied
                code in setOf("VERSION_MISMATCH", "CHANNEL_NOT_ALLOWED", "REMOTE_UNSUPPORTED") ->
                    R.string.computer_files_unsupported
                code in setOf("NOT_CONNECTED", "DEVICE_OFFLINE", "LINK_NOT_OPEN", "TIMEOUT") ->
                    R.string.computer_files_offline
                else -> R.string.computer_files_failed
            }
            throw ComputerFilesIssue(reason)
        }
    }

    private suspend fun preview(path: String): ComputerLocation {
        if (!path.allowedPath()) throw ComputerFilesIssue(R.string.computer_files_denied, false)
        val separator = if (drive.containsMatchIn(path)) '\\' else '/'
        val name = path.substringAfterLast(separator)
        val type = fileType(name) ?: throw ComputerFilesIssue(R.string.computer_files_not_folder, false)
        val parent = path.substring(0, path.lastIndexOf(separator).coerceAtLeast(if (separator == '\\') 3 else 1))
        val image = type == "image/webp"
        suspend fun request(op: String): JSONObject {
            checkCurrent()
            val args = JSONObject().put("workdir", parent).put("relPath", name).put("op", op)
            val result = rpc.invoke("file-browser:remote-op", JSONArray().put(args))
            checkCurrent()
            return result as? JSONObject ?: invalidResult()
        }
        val stat = request("stat")
        if (stat.opt("type") != "file" || stat.opt("relPath") != name || !stat.isNull("symlinkTarget")) invalidResult()
        val size = (stat.opt("size") as? Number)?.toDouble() ?: invalidResult()
        if (size !in 0.0..9007199254740991.0 || size.toLong().toDouble() != size) invalidResult()
        if (type == "video" || type == "download") {
            if (size.toLong() !in 1..MAX_DELIVERED_FILE_BYTES) throw ComputerFilesIssue(R.string.computer_files_large, false)
            return ComputerBinary(path, name, size.toLong(), stat.opt("mtimeMs") as? Number,
                type == "video" && size <= MAX_VIDEO_BYTES)
        }
        if (!image && size > TEXT_LIMIT) throw ComputerFilesIssue(R.string.computer_text_large, false)
        val response = request(if (image) "thumbnail" else "readFile")
        if (response.opt("ok") != true) throw ComputerFilesIssue(R.string.computer_preview_failed)
        val bytes = withContext(Dispatchers.Default) {
            val data = if (image) response else response.optJSONObject("data") ?: invalidResult()
            if ((data.opt("size") as? Number)?.toDouble() != size ||
                !stat.isNull("mtimeMs") && stat.opt("mtimeMs") != data.opt("mtimeMs")) invalidResult()
            if (image) {
                val base64 = data.opt("dataBase64") as? String ?: invalidResult()
                if (data.opt("mimeType") != "image/webp" || base64.length > 4 * ((THUMB_LIMIT + 2) / 3)) invalidResult()
                val raw = try { Base64.getDecoder().decode(base64) } catch (_: IllegalArgumentException) { invalidResult() }
                if (raw.size !in 12..THUMB_LIMIT || raw.decodeToString(0, 4) != "RIFF" ||
                    raw.decodeToString(8, 12) != "WEBP") invalidResult()
                raw
            } else {
                if (data.opt("relPath") != name || data.has("resolvedPath") && data.opt("resolvedPath") != name ||
                    data.has("contentEncoding") || data.optBoolean("truncated") || data.optBoolean("notUtf8")) invalidResult()
                val text = data.opt("content") as? String ?: invalidResult()
                if (text.length > TEXT_LIMIT || text.any { it == '\u0000' || it in '\u202a'..'\u202e' ||
                        it in '\u2066'..'\u2069' } || !Charsets.UTF_8.newEncoder().canEncode(text)) invalidResult()
                text.toByteArray().also { if (it.size > TEXT_LIMIT) invalidResult() }
            }
        }
        checkCurrent()
        return ComputerPreview(path, TaskAttachment(name, type, bytes))
    }

    suspend fun transfer(
        file: ComputerBinary, video: Boolean, output: OutputStream, progress: (Long, Long) -> Unit
    ) {
        if (video && !file.playable || file.size !in 1..MAX_DELIVERED_FILE_BYTES || !file.path.allowedPath()) invalidResult()
        val verified = open(file.path) as? ComputerBinary ?: invalidResult()
        if (verified.path != file.path || verified.name != file.name || verified.size != file.size ||
            verified.modified != file.modified || verified.playable != file.playable) invalidResult()
        val sep = if (drive.containsMatchIn(file.path)) '\\' else '/'
        val parent = file.path.substring(0, file.path.lastIndexOf(sep).coerceAtLeast(if (sep == '\\') 3 else 1))
        val request = JSONObject().put("op", "fileUrl").put("workdir", parent).put("relPath", file.name)
        checkCurrent()
        val answer = rpc.invoke("file-browser:remote-op", JSONArray().put(request)) as? JSONObject ?: invalidResult()
        checkCurrent()
        val url = answer.string("url") ?: invalidResult()
        if (answer.opt("ok") != true || (answer.opt("size") as? Number)?.toDouble() != file.size.toDouble() ||
            file.modified != null && answer.opt("mtimeMs") != file.modified ||
            !validComputerFileUrl(url, parent, file)) invalidResult()
        rpc.readComputerFile(url, file, video, output, current, progress)
    }
}

/** Only the exact reference returned by the desktop for this stat is a file-peer capability.
 * Never pass a URL from Markdown to the peer, including SSH/session-scoped references. */
internal fun validComputerFileUrl(url: String, parent: String, file: ComputerBinary): Boolean {
    val prefix = "xdt-file://open?"
    if (url.length > 32768 || !url.startsWith(prefix) || '#' in url) return false
    val fields = mutableMapOf<String, String>()
    for (part in url.removePrefix(prefix).split('&', limit = 4)) {
        val key = part.substringBefore('=')
        if (key !in setOf("path", "baseDir", "maxBytes") || key in fields) return false
        fields[key] = try { URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }
            catch (_: IllegalArgumentException) { return false }
    }
    return fields["path"] == file.path && fields["baseDir"] == parent && fields["maxBytes"] == file.size.toString()
}
