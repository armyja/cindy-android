package dev.armyja.cindylite.tasks

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.io.OutputStream

private val clipSessionPattern = Regex("[a-zA-Z0-9_-]{1,256}")
private val clipLeafPattern = Regex("[a-zA-Z0-9_-]{1,180}\\.[a-zA-Z0-9]{1,12}")
private val videoClipExts = setOf("mp4", "m4v", "mov", "3gp", "webm", "mkv")
private val audioClipExts = setOf("mp3", "m4a", "aac", "wav", "ogg", "opus", "flac", "webm")
private val videoBlobPattern = Regex("cindy-media://blobs/([a-f0-9]{64})\\.(mp4|m4v|mov|webm)")
private val audioBlobPattern = Regex("cindy-media://blobs/([a-f0-9]{64})\\.(mp3|m4a|aac|wav|ogg|opus|flac|webm)")

internal sealed interface AnswerClipSource {
    val name: String

    class Managed(val url: String, override val name: String, val digest: String?) : AnswerClipSource {
        override fun toString() = "Managed(redacted)"
    }

    class WorkspaceFile(val ref: AnswerWorkspaceFile) : AnswerClipSource {
        override val name: String get() = ref.name
        override fun toString() = "WorkspaceFile(redacted)"
    }
}

private fun clipExtAllowed(kind: String, ext: String): Boolean = when (kind) {
    "video" -> ext.lowercase() in videoClipExts
    "audio" -> ext.lowercase() in audioClipExts
    else -> false
}

private fun hasAllowedClipExt(kind: String, name: String): Boolean {
    val dot = name.lastIndexOf('.')
    return dot > 0 && dot < name.lastIndex && clipExtAllowed(kind, name.substring(dot + 1))
}

private fun parseManagedClip(kind: String, normalized: String, session: String?): AnswerClipSource.Managed? {
    if (normalized.startsWith("cindy-media://blobs/")) {
        val match = (if (kind == "audio") audioBlobPattern else videoBlobPattern).matchEntire(normalized)
            ?: return null
        val digest = match.groupValues[1]
        val ext = match.groupValues[2]
        return AnswerClipSource.Managed(normalized, "$digest.$ext", digest)
    }
    val schemePrefix = when {
        normalized.startsWith("xdt-image://") -> "xdt-image://"
        kind == "video" && normalized.startsWith("xdt-video://") -> "xdt-video://"
        kind == "audio" && normalized.startsWith("xdt-audio://") -> "xdt-audio://"
        else -> return null
    }
    val rest = normalized.removePrefix(schemePrefix)
    val srcSession = rest.substringBefore('/', "")
    val leaf = rest.substringAfter('/', "")
    if (!clipSessionPattern.matches(srcSession) || (session != null && srcSession != session)) return null
    if (!clipLeafPattern.matches(leaf) || !hasAllowedClipExt(kind, leaf)) return null
    return AnswerClipSource.Managed(normalized, leaf, null)
}

internal fun answerClipSourceValid(kind: String, src: String): Boolean {
    if (kind != "video" && kind != "audio") return false
    val normalized = answerSource(src) ?: return false
    if (parseManagedClip(kind, normalized, session = null) != null) return true
    // Reject network URLs, file://, xdt-file://, cindy-remote-media:// and mismatched handles.
    if ("://" in normalized) return false
    val ref = AnswerWorkspaceFile.resolve("/work", normalized)
        ?: AnswerWorkspaceFile.resolve("C:\\work", normalized)
        ?: return false
    return hasAllowedClipExt(kind, ref.name)
}

internal fun resolveAnswerClipSource(
    session: String,
    kind: String,
    src: String,
    workdir: String?
): AnswerClipSource? {
    if ((kind != "video" && kind != "audio") || !clipSessionPattern.matches(session)) return null
    val normalized = answerSource(src) ?: return null
    parseManagedClip(kind, normalized, session)?.let { return it }
    if ("://" in normalized) return null
    val ref = AnswerWorkspaceFile.resolve(workdir, normalized) ?: return null
    if (!hasAllowedClipExt(kind, ref.name)) return null
    return AnswerClipSource.WorkspaceFile(ref)
}

internal fun answerClipDisplayName(kind: String, src: String): String? {
    val raw = answerSource(src) ?: return null
    val name = raw.substringAfterLast('/').substringAfterLast('\\').substringBefore('?').substringBefore('#')
    return name.takeIf { it.length <= 128 && hasAllowedClipExt(kind, it) }
}

/**
 * Stream a verified audio or video clip referenced by a cindy-ui answer card into [output].
 * Managed blobs and same-session handles go straight to the bounded file-peer reader.
 * Workspace relative paths delegate stat, non-symlink and fileUrl verification to [answerDownload].
 */
internal suspend fun TaskRpc.readAnswerClip(
    session: String,
    kind: String,
    src: String,
    workdir: String?,
    output: OutputStream,
    authorized: () -> Boolean,
    progress: (Long, Long) -> Unit
) {
    if (kind != "video" && kind != "audio") throw IOException()
    currentCoroutineContext().ensureActive()
    if (!authorized()) throw IOException()
    val maxBytes = if (kind == "audio") MAX_AUDIO_BYTES else MAX_VIDEO_BYTES
    val limitError: () -> IOException = { if (kind == "audio") AudioLimit() else VideoLimit() }
    val formatError: () -> IOException = { if (kind == "audio") AudioFormat() else VideoFormat() }

    when (val source = resolveAnswerClipSource(session, kind, src, workdir) ?: throw formatError()) {
        is AnswerClipSource.Managed -> readVerifiedClip(
            url = source.url,
            kind = kind,
            name = source.name,
            expectedSize = null,
            expectedDigest = source.digest,
            output = output,
            authorized = authorized,
            progress = progress
        )
        is AnswerClipSource.WorkspaceFile -> {
            val download = answerDownload(
                ref = source.ref,
                limit = maxBytes,
                authorized = authorized,
                tooLarge = limitError
            )
            readVerifiedClip(
                url = download.url,
                kind = kind,
                name = download.file.name,
                expectedSize = download.file.size,
                expectedDigest = null,
                output = output,
                authorized = authorized,
                progress = progress
            )
        }
    }
}
