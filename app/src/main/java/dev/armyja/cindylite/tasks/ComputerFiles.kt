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
import java.net.URLDecoder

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

internal data class ComputerDirectory(
    val path: String,
    val parent: String?,
    val entries: List<ComputerFile>,
    val truncated: Boolean = false
) {
    override fun toString() = "ComputerDirectory(redacted)"
}

internal class ComputerFilesIssue(@StringRes id: Int) : IOException(tr(id))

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

private fun decodePath(raw: String): String? {
    if (raw.length > MAX_PATH * 3 || '?' in raw || '#' in raw || escapedSeparator.containsMatchIn(raw)) return null
    if ('%' !in raw) return raw
    return try {
        URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** Decode Markdown destinations once. Names returned by the computer are always literal. */
internal fun computerLinkPath(raw: String): String? {
    if (raw.startsWith("file:///", ignoreCase = true)) return computerPath(raw)
    if (!raw.startsWith('/') && !raw.startsWith('~') && !drive.containsMatchIn(raw)) return null
    return decodePath(raw)?.let(::literalPath)
}

internal fun computerPath(raw: String): String? {
    if (!raw.startsWith("file:///", ignoreCase = true)) return literalPath(raw)
    val path = decodePath(raw.drop("file://".length)) ?: return null
    if ('\\' in path) return null
    val local = if (drive.containsMatchIn(path.drop(1))) path.drop(1) else path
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

private fun checkedDirectory(requested: String, stat: JSONObject): String {
    when (stat.opt("kind")) {
        "missing" -> throw ComputerFilesIssue(R.string.computer_files_missing)
        "file" -> throw ComputerFilesIssue(R.string.computer_files_not_folder)
        "dir" -> Unit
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

/** One user's explicit directory request. Check the local path before listDir, because
 * file-browser:remote-op alone can also address a workdir belonging to an SSH session. */
internal class ComputerFiles(
    private val rpc: TaskRpc,
    private val current: () -> Boolean
) {
    private suspend fun checkCurrent() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw ComputerFilesIssue(R.string.computer_files_stale)
    }

    suspend fun list(path: String): ComputerDirectory {
        val requested = computerPath(path) ?: throw ComputerFilesIssue(R.string.computer_files_invalid_path)
        checkCurrent()
        try {
            val stat = rpc.invoke("fs:stat-path", JSONArray().put(JSONObject().put("path", requested)))
            checkCurrent()
            val root = checkedDirectory(requested, stat as? JSONObject ?: invalidResult())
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
}
