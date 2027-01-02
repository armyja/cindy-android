package dev.armyja.cindylite.tasks

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream

/** Bound to one answer in one task visit. Node IDs and resolved sources are claims
 * from the renderer. Verify both against the current answer before reading any bytes. */
internal interface AnswerMedia {
    suspend fun picture(nodeId: String, src: String, thumbnail: Boolean): TaskAttachment?

    suspend fun play(
        nodeId: String, kind: String, src: String, output: OutputStream,
        progress: (Long, Long) -> Unit
    )
}

private val mediaScheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
private val schemes = setOf("https", "http", "file", "xdt-file", "xdt-image", "xdt-video", "xdt-audio",
    "cindy-media", "cindy-remote-media")
private val mediaControl = Regex("[\\p{Cc}\\p{Cf}\\p{Cs}\\p{Zl}\\p{Zp}\\uFFFD]")

/** Syntax only. Never use the presence of an address as permission to open it. */
internal fun answerSource(raw: Any?): String? {
    if (raw !is String || raw.length > 2048 || mediaControl.containsMatchIn(raw)) return null
    val src = raw.trim().ifEmpty { return null }
    val prefix = mediaScheme.find(src)?.value ?: return src
    if (prefix.length == 2 && src.getOrNull(2) in listOf('/', '\\')) return src
    val scheme = prefix.dropLast(1).lowercase()
    if (scheme !in schemes || !src.startsWith("//", prefix.length) ||
        src.length == prefix.length + 2 || src.any { it.isWhitespace() }) return null
    return scheme + src.substring(prefix.length - 1)
}

internal class AnswerWorkspaceFile private constructor(
    val fullPath: String, val parent: String, val name: String
) {
    override fun toString() = "AnswerWorkspaceFile(redacted)"

    companion object {
        /** The task's own root is the only authority for relative media paths. */
        fun resolve(workdir: String?, raw: String): AnswerWorkspaceFile? {
            val root = workdir?.let(::computerPath)?.takeIf { it.allowedPath() } ?: return null
            val src = answerSource(raw)?.removePrefix("./") ?: return null
            val windows = root.getOrNull(1) == ':'
            if (src.length !in 1..1024 || src.startsWith('~') || src.startsWith('-') ||
                src.any { it in ":%@?#|;&$=*\"<>" } || !windows && '\\' in src) return null
            val parts = src.split('/', '\\')
            if (parts.any { it.isBlank() || it != it.trim() || it == "." || it == ".." }) return null
            val sep = if (windows) "\\" else "/"
            val prefix = root.removeSuffix(sep) + sep
            val path = prefix + parts.joinToString(sep)
            // computerPath excludes reserved Windows names and invalid path components.
            if (computerPath(path) != path || !path.allowedPath()) return null
            return AnswerWorkspaceFile(path, if (parts.size == 1) root else path.substringBeforeLast(sep), parts.last())
        }
    }
}

/** The download handle is minted by the current computer after an exact, non-symlink stat. */
internal class AnswerDownload(val url: String, val file: ComputerBinary)

internal suspend fun TaskRpc.answerDownload(
    ref: AnswerWorkspaceFile, limit: Long, authorized: () -> Boolean,
    tooLarge: () -> IOException = { IOException() }
): AnswerDownload {
    suspend fun checkAccess() {
        currentCoroutineContext().ensureActive()
        if (!authorized()) throw IOException()
    }
    suspend fun call(channel: String, request: JSONObject): JSONObject {
        checkAccess()
        val result = withTimeoutOrNull(10_000L) { invoke(channel, JSONArray().put(request)) }
        checkAccess()
        return result as? JSONObject ?: throw IOException()
    }
    suspend fun request(op: String) = call("file-browser:remote-op",
        JSONObject().put("op", op).put("workdir", ref.parent).put("relPath", ref.name))
    val resolved = call("fs:stat-path", JSONObject().put("path", ref.fullPath))
    if (resolved.opt("kind") != "file" || resolved.opt("resolvedPath") != ref.fullPath) throw IOException()
    val stat = request("stat")
    if (stat.opt("type") != "file" || stat.opt("relPath") != ref.name || !stat.isNull("symlinkTarget")) throw IOException()
    val size = (stat.opt("size") as? Number)?.toDouble() ?: throw IOException()
    if (!size.isFinite() || size <= 0 || size.toLong().toDouble() != size) throw IOException()
    if (size > limit) throw tooLarge()
    val modified = stat.opt("mtimeMs") as? Number
    val file = ComputerBinary(ref.fullPath, ref.name, size.toLong(), modified, playable = false)
    val reply = request("fileUrl")
    val url = reply.opt("url") as? String ?: throw IOException()
    if (reply.opt("ok") != true || (reply.opt("size") as? Number)?.toDouble() != size ||
        modified != null && reply.opt("mtimeMs") != modified || !validComputerFileUrl(url, ref.parent, file)
    ) throw IOException()
    return AnswerDownload(url, file)
}
