package dev.armyja.cindylite.im

import dev.armyja.cindylite.tasks.TaskAttachment
import java.nio.charset.CharacterCodingException

internal const val CHAT_MARKDOWN = "text/markdown"
internal const val MAX_CHAT_MARKDOWN = 256 * 1024

private val markdownTypes = setOf(CHAT_MARKDOWN, "text/x-markdown", "application/markdown", "application/x-markdown")
private val genericTextTypes = setOf("", "text/plain", "application/octet-stream", "binary/octet-stream", "application/unknown")
private val markdownExtensions = setOf("md", "markdown", "mdown", "mkd")

/** Only the authenticated media record determines the filename and format, never a message caption. */
internal fun isChatMarkdown(name: String, type: String?): Boolean {
    if (name.length !in 1..TaskAttachment.MAX_NAME_BYTES || name.isBlank() ||
        name.toByteArray().size > TaskAttachment.MAX_NAME_BYTES || (type?.length ?: 0) > 512 ||
        name.any { it == '/' || it == '\\' || it.isISOControl() || it.category == CharCategory.FORMAT }) return false
    val explicit = type.orEmpty().substringBefore(';').trim().lowercase() in markdownTypes
    val extension = name.substringAfterLast('.', "").lowercase()
    return markdownStorageType(type) && (extension in markdownExtensions || explicit && '.' !in name)
}

internal fun markdownStorageType(type: String?): Boolean {
    if (type != null && (type.length > 512 || type.any { it.isISOControl() })) return false
    val parts = type.orEmpty().lowercase().split(';')
    val mime = parts.first().trim()
    if (mime !in markdownTypes && mime !in genericTextTypes) return false
    return parts.drop(1).all { parameter ->
        parameter.substringBefore('=').trim() != "charset" ||
            parameter.substringAfter('=', "").trim().trim('"', '\'') in setOf("utf-8", "utf8")
    }
}

/** Decode without replacement characters. Keep tabs and line endings, reject binary and direction overrides. */
internal fun TaskAttachment.markdownText(): String? {
    if (mime != CHAT_MARKDOWN || bytes.size !in 1..MAX_CHAT_MARKDOWN) return null
    val text = try {
        bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    } catch (_: CharacterCodingException) {
        return null
    }
    if (text.isBlank() || text.any { (it.isISOControl() && it != '\t' && it != '\n' && it != '\r') ||
            it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) return null
    return text.replace("\r\n", "\n").replace('\r', '\n')
}
