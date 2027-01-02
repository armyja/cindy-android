package dev.armyja.cindylite.im

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal const val PRESET_CINDY = "cindy://avatar/preset/cindy"
internal const val PRESET_DASH = "cindy://avatar/preset/dash"
internal const val PRESET_LIZI = "cindy://avatar/preset/lizi"
private val presetPictures = setOf(PRESET_CINDY, PRESET_DASH, PRESET_LIZI)
private val avatarFields = arrayOf("groupAvatar", "avatar", "defaultAvatarUrl", "avatarUrl")

/** Chat pictures are public, credential-free GETs. No DNS resolution in the parser.
 * Literal IPs bypass the DNS filter in some HTTP stacks, so require a public DNS name. */
internal fun chatAvatarUrl(raw: String?): HttpUrl? {
    if (raw == null || raw.length !in 9..4096 || !raw.startsWith("https://", true) ||
        raw.any { it.isWhitespace() || it.isISOControl() || it in "\\#" }) return null
    val authority = raw.substring(8).substringBefore('/').substringBefore('?')
    if (authority.isEmpty() || '@' in authority || '%' in authority) return null
    val url = raw.toHttpUrlOrNull() ?: return null
    val host = url.host.trimEnd('.')
    if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
        '.' !in host || ':' in host || host.all { it.isDigit() || it == '.' } ||
        host.substringAfterLast('.') in setOf("localhost", "local", "internal", "invalid")) return null
    return url
}

internal fun chatSymbol(raw: String?): String? {
    if (raw.isNullOrBlank() || raw.length > 16) return null
    var index = 0
    var symbol = false
    while (index < raw.length) {
        val cp = raw.codePointAt(index)
        when {
            cp == 0x200d || cp in 0xfe00..0xfe0f || cp == 0x20e3 -> Unit
            (cp in '0'.code..'9'.code || cp == '#'.code || cp == '*'.code) && raw.endsWith('\u20e3') -> Unit
            Character.getType(cp) in symbolTypes -> symbol = true
            else -> return null
        }
        index += Character.charCount(cp)
    }
    return raw.takeIf { symbol || it.endsWith('\u20e3') && it.length > 1 }
}

private val symbolTypes = setOf(Character.OTHER_SYMBOL.toInt(), Character.MATH_SYMBOL.toInt(),
    Character.CURRENCY_SYMBOL.toInt(), Character.MODIFIER_SYMBOL.toInt())

internal fun chatPicture(value: String?): String? {
    if (value == null || value.length > 4096) return null
    val raw = value.trim()
    if (raw in presetPictures) return raw
    return chatAvatarUrl(raw)?.toString() ?: chatSymbol(raw)
}

internal fun JSONObject.memberPicture(): String? {
    for (key in avatarFields) chatPicture(opt(key) as? String)?.let { return it }
    return null
}

internal fun JSONObject.groupPicture() = memberPicture()

/** A bounded, display-only index from a verified snapshot. Never use it for permissions or mentions. */
internal fun JSONObject.snapshotPictures(room: String): Map<String, String> {
    val members = optJSONArray("members") ?: return emptyMap()
    val pictures = linkedMapOf<String, String>()
    var remaining = 16 * 1024
    for (index in 0 until minOf(512, members.length())) {
        val row = members.optJSONObject(index) ?: continue
        if (row.opt("state") != "joined" || row.opt("kind") !in memberKinds ||
            !row.isNull("conversationId") && row.opt("conversationId") != room) continue
        val id = row.opt("id") as? String ?: continue
        if (!chatUuid.matches(id)) continue
        val avatar = row.memberPicture() ?: continue
        if (avatar.length > remaining) continue
        if (pictures.putIfAbsent(id, avatar) == null) remaining -= avatar.length
        if (pictures.size == 128 || remaining <= 0) break
    }
    return pictures
}

private val memberKinds = setOf("bot", "human", "integration")
