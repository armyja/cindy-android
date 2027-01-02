package dev.armyja.cindylite.auth

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Only the active, authenticated membership supplies this value. Never save it in the account picker. */
internal data class AccountPortrait(
    val owner: String, val name: String, val url: HttpUrl?,
    val email: String? = null, val organization: String? = null
) {
    override fun toString() = "AccountPortrait(redacted)"
}

private val publicAvatar = Regex(
    """https://(?:hotfix|oss)\.cindy\.app/cindy/public/avatar/(?:[A-Za-z0-9_-]{1,128}/){1,4}[A-Za-z0-9_-]{1,128}\.(?:png|jpe?g|webp|gif)"""
)
private val googlePortrait = Regex(
    """https://lh[3-6]\.googleusercontent\.com/(?:a-?|ogw)/[A-Za-z0-9_-]{1,512}(?:=[swh][0-9]{1,4}(?:-[A-Za-z0-9]{1,16}){0,8})?"""
)

internal fun publicAvatarUrl(value: String?): HttpUrl? {
    if (value == null || value.length !in 1..1024 || !publicAvatar.matches(value)) return null
    return value.toHttpUrlOrNull()?.takeIf { it.toString() == value }
}

/** Only an authenticated membership can supply the account portrait. Chat avatars use an isolated policy. */
internal fun accountAvatarUrl(value: String?): HttpUrl? {
    if (value == null || value.length !in 1..1024) return null
    if (!googlePortrait.matches(value)) return publicAvatarUrl(value)
    return value.toHttpUrlOrNull()?.takeIf { it.toString() == value }
}
