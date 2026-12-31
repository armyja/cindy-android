package dev.armyja.cindylite.tasks

import java.net.URLDecoder

data class TaskReference(
    val sessionId: String,
    val deviceId: String? = null,
    val label: String? = null,
    val messageId: String? = null
)

private val taskUrl = Regex(
    """(?:cindy|xdt-maker)://session/([A-Za-z0-9._~!'()*%-]+)/*(?:\?([A-Za-z0-9._~!'()*%&=-]*))?(?:#[A-Za-z0-9._~%-]*)?"""
)

// Call on a complete link destination. Markdown supplies the display label separately.
internal fun parseTaskReference(url: String): TaskReference? {
    if (url.length > 8192) return null
    val match = taskUrl.matchEntire(url) ?: return null
    val session = decodeTaskPart(match.groupValues[1]) ?: return null
    var device: String? = null
    var message: String? = null
    for (part in match.groupValues[2].splitToSequence('&')) {
        val value = part.substringAfter('=', "")
        if (value.isEmpty()) continue
        when (part.substringBefore('=')) {
            "device" -> {
                // Never silently reroute a malformed or ambiguous device to the current computer.
                val id = decodeTaskPart(value) ?: return null
                if (device != null && device != id) return null
                device = id
            }
            "message" -> if (message == null) message = decodeTaskPart(value)
        }
    }
    return TaskReference(session, device, messageId = message)
}

private fun decodeTaskPart(raw: String): String? = try {
    // The grammar admits encoded %2B only, so form decoding cannot turn a plus into a space.
    URLDecoder.decode(raw, "UTF-8").takeUnless { id ->
        id.isBlank() || id == "." || id == ".." || id.any {
            it.isISOControl() || it == '\uFFFD' || it == '\\' ||
                it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069'
        }
    }
} catch (_: IllegalArgumentException) {
    null
}
