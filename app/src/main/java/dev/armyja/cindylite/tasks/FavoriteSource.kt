package dev.armyja.cindylite.tasks

import org.json.JSONArray
import org.json.JSONObject

internal const val AGENT_DEVICE_FAVORITE_PREFIX = "agent-device-favorite:"
internal const val PROVIDER_SHARE_FAVORITE_PREFIX = "provider-share-favorite:"
internal const val MODEL_GROUP_FAVORITE_PROVIDER_ID = "model-group-favorite:"
internal const val MAX_FAVORITE_WIRE_CHARS = 512
internal const val MAX_SHARE_FAVORITE_INTERMEDIATE_CHARS = 2048

private val shareRegions = setOf("cn", "global")
private val reservedPrefixes = arrayOf(
    AGENT_DEVICE_FAVORITE_PREFIX,
    PROVIDER_SHARE_FAVORITE_PREFIX,
    MODEL_GROUP_FAVORITE_PROVIDER_ID,
    "share:" // Identifies a virtual device, never a provider.
)

public enum class FavoriteFast { FAST, ULTRAFAST }

@ConsistentCopyVisibility
public data class FavoriteSource internal constructor(internal val wireId: String?) {
    override fun toString(): String =
        if (wireId == null) "FavoriteSource(invalid)" else "FavoriteSource(redacted)"
}

private val invalidSource = FavoriteSource(null)

private fun JSONObject.hasNonNull(key: String): Boolean = has(key) && !isNull(key)

/** A malformed identity must never silently become an absent identity. */
private fun JSONObject.optionalStrictString(key: String): Pair<Boolean, String?> {
    if (!hasNonNull(key)) return true to null
    val value = opt(key) as? String ?: return false to null
    return value.isNotBlank() to value
}

private fun String.validSegment(maxLen: Int = MAX_FAVORITE_WIRE_CHARS): Boolean =
    length in 1..maxLen && isNotBlank() && this == trim() &&
        "://" !in this && none { it.isISOControl() || it == '*' }

private fun String.hasReservedPrefix(): Boolean = reservedPrefixes.any(::startsWith)

private fun jsonString(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) when (ch) {
        '"' -> append("\\\"")
        '\\' -> append("\\\\")
        '\b' -> append("\\b")
        '\u000c' -> append("\\f")
        '\n' -> append("\\n")
        '\r' -> append("\\r")
        '\t' -> append("\\t")
        else -> if (ch.code < 0x20) {
            append("\\u")
            append(ch.code.toString(16).padStart(4, '0'))
        } else append(ch)
    }
    append('"')
}

// Match JS JSON.stringify byte-for-byte (Android's JSONArray.toString escapes '/' as '\/').
private fun encodeArray(vararg items: String): String =
    items.joinToString(prefix = "[", postfix = "]", separator = ",") { jsonString(it) }

private fun parseStringTuple(payload: String, size: Int, maxLen: Int): List<String>? {
    if (payload.length !in 2..maxLen || !payload.startsWith('[') || !payload.endsWith(']')) return null
    val wrapped = try {
        BoundedJson("{\"a\":$payload}", maxDepth = 2, maxItems = 8, maxString = maxLen).readObject()
    } catch (_: Exception) {
        return null
    }
    if (wrapped.length() != 1) return null
    val array: JSONArray = wrapped.optJSONArray("a") ?: return null
    if (array.length() != size) return null
    return List(size) { i -> array.opt(i) as? String ?: return null }
}

private fun validInnerProvider(inner: String, maxLen: Int): Boolean {
    if (!inner.validSegment(maxLen) || inner.hasReservedPrefix()) return false
    return !inner.startsWith("acp-plugin:") || isLocalPlugin(inner)
}

private data class ParsedSource(
    val kind: String,
    val wireId: String,
    val inner: String? = null,
    val deviceId: String? = null,
    val shareId: String? = null,
    val memberId: String? = null,
    val region: String? = null
)

private fun buildDeviceSource(deviceId: String, inner: String): ParsedSource? {
    if (!deviceId.validSegment() || deviceId.startsWith("share:") || !validInnerProvider(inner, MAX_FAVORITE_WIRE_CHARS)) {
        return null
    }
    val wire = AGENT_DEVICE_FAVORITE_PREFIX + encodeArray(deviceId, inner)
    if (wire.length > MAX_FAVORITE_WIRE_CHARS) return null
    return ParsedSource("agent-device", wire, inner, deviceId = deviceId)
}

private fun buildShareSource(shareId: String, memberId: String, inner: String, region: String): ParsedSource? {
    if (!shareId.validSegment(MAX_SHARE_FAVORITE_INTERMEDIATE_CHARS) ||
        !memberId.validSegment(MAX_SHARE_FAVORITE_INTERMEDIATE_CHARS) ||
        !validInnerProvider(inner, MAX_SHARE_FAVORITE_INTERMEDIATE_CHARS) ||
        region !in shareRegions
    ) return null
    val wire = PROVIDER_SHARE_FAVORITE_PREFIX + encodeArray(shareId, memberId, inner, region)
    if (wire.length > MAX_FAVORITE_WIRE_CHARS) return null
    return ParsedSource("provider-share", wire, inner, shareId = shareId, memberId = memberId, region = region)
}

private fun parseEncodedSource(raw: String, maxLen: Int): ParsedSource? {
    if (raw.isEmpty() || raw.length > maxLen || raw.any(Char::isISOControl)) return null
    return when {
        raw == MODEL_GROUP_FAVORITE_PROVIDER_ID ->
            ParsedSource("model-group", MODEL_GROUP_FAVORITE_PROVIDER_ID)
        raw.startsWith(MODEL_GROUP_FAVORITE_PROVIDER_ID) -> null
        raw.startsWith(AGENT_DEVICE_FAVORITE_PREFIX) -> {
            val parts = parseStringTuple(raw.removePrefix(AGENT_DEVICE_FAVORITE_PREFIX), 2, maxLen) ?: return null
            buildDeviceSource(parts[0], parts[1])?.takeIf { raw == it.wireId }
        }
        raw.startsWith(PROVIDER_SHARE_FAVORITE_PREFIX) -> {
            val parts = parseStringTuple(raw.removePrefix(PROVIDER_SHARE_FAVORITE_PREFIX), 4, maxLen) ?: return null
            buildShareSource(parts[0], parts[1], parts[2], parts[3])?.takeIf { raw == it.wireId }
        }
        else -> null
    }
}

internal fun isValidFavoriteProviderId(providerId: String, agent: String? = null): Boolean {
    if (providerId.isEmpty() || providerId.length > MAX_FAVORITE_WIRE_CHARS || providerId.any(Char::isISOControl)) {
        return false
    }
    if (providerId.hasReservedPrefix()) {
        val parsed = parseEncodedSource(providerId, MAX_FAVORITE_WIRE_CHARS) ?: return false
        if (parsed.kind == "model-group" || parsed.inner?.startsWith("acp-plugin:") == true) {
            return agent == null || agent == "cc"
        }
        return true
    }
    if (!providerId.validSegment()) return false
    return !providerId.startsWith("acp-plugin:") || (isLocalPlugin(providerId) && (agent == null || agent == "cc"))
}

internal fun isValidFavoritePluginSource(providerId: String): Boolean =
    isValidFavoriteProviderId(providerId, agent = "cc") && (
        providerId.startsWith("acp-plugin:") ||
            parseEncodedSource(providerId, MAX_FAVORITE_WIRE_CHARS)?.inner?.startsWith("acp-plugin:") == true
        )

private fun pluginBaseAndHost(providerId: String): Pair<String, String?>? {
    if (!providerId.startsWith("acp-plugin:")) return null
    val idx = providerId.lastIndexOf('@')
    if (idx < 0) return if (isLocalPlugin(providerId)) providerId to null else null
    val base = providerId.substring(0, idx)
    val host = providerId.substring(idx + 1)
    return if (isLocalPlugin(base) && host.validSegment()) base to host else null
}

private fun matchesProvider(providerId: String, inner: String, deviceId: String?): Boolean {
    if (providerId == inner) return true
    if (deviceId != null) {
        val split = pluginBaseAndHost(providerId) ?: return false
        return split.second == deviceId && split.first == inner
    }
    return false
}

private fun JSONObject.readRegion(): Pair<Boolean, String?> {
    val (rOk, rVal) = optionalStrictString("region")
    if (!rOk) return false to null
    var ownerRegion: String? = null
    if (hasNonNull("owner")) {
        val owner = opt("owner") as? JSONObject ?: return false to null
        val (orOk, orVal) = owner.optionalStrictString("region")
        if (!orOk) return false to null
        ownerRegion = orVal
    }
    if (rVal != null && ownerRegion != null && rVal != ownerRegion) return false to null
    return true to (rVal ?: ownerRegion)
}

private fun parseMetadataSourceObject(providerId: String, obj: JSONObject): ParsedSource? {
    val (kOk, kind) = obj.optionalStrictString("kind")
    val (tOk, type) = obj.optionalStrictString("type")
    if (!kOk || !tOk || (kind != null && type != null && kind != type)) return null
    val tag = kind ?: type
    val (pOk, innerDeclared) = obj.optionalStrictString("providerId")
    if (!pOk) return null
    val (sOk, shareId) = obj.optionalStrictString("shareId")
    val (mOk, memberId) = obj.optionalStrictString("memberId")
    val (rOk, region) = obj.readRegion()
    val (d1Ok, d1) = obj.optionalStrictString("deviceId")
    val (d2Ok, d2) = obj.optionalStrictString("agentDeviceId")
    if (!sOk || !mOk || !rOk || !d1Ok || !d2Ok) return null
    if (d1 != null && d2 != null && d1 != d2) return null

    val isShare = shareId != null || memberId != null
    val isDevice = d1 != null || d2 != null
    if (isShare && isDevice) return null
    when (tag) {
        null -> Unit
        "provider-share", "providerShare", "share" -> if (!isShare) return null
        "agent-device", "agentDevice", "device" -> if (!isDevice) return null
        "model-group", "modelGroup" -> if (isShare || isDevice) return null
        else -> return null
    }
    return when {
        tag in setOf("model-group", "modelGroup") && !isShare && !isDevice ->
            if (providerId == MODEL_GROUP_FAVORITE_PROVIDER_ID && (innerDeclared == null || innerDeclared == providerId)) {
                ParsedSource("model-group", MODEL_GROUP_FAVORITE_PROVIDER_ID)
            } else null
        isShare -> {
            val inner = innerDeclared ?: return null
            if (shareId == null || memberId == null || region == null) return null
            if (!matchesProvider(providerId, inner, null)) return null
            buildShareSource(shareId, memberId, inner, region)
        }
        isDevice -> {
            val deviceId = d1 ?: d2 ?: return null
            val inner = innerDeclared ?: pluginBaseAndHost(providerId)?.first ?: providerId
            if (!matchesProvider(providerId, inner, deviceId)) return null
            buildDeviceSource(deviceId, inner)
        }
        else -> null
    }
}

/**
 * Resolves a provider or plugin engine's favorite source from catalog metadata.
 * - Returns `null` when no extra source metadata is provided and plain `providerId` is valid.
 * - Returns `FavoriteSource(null)` when source metadata is malformed, ambiguous, or conflicting
 *   (callers must disable favoriting rather than falling back to local `providerId`).
 */
internal fun catalogFavoriteSource(providerId: String, metadata: JSONObject): FavoriteSource? {
    if (providerId.isEmpty() || providerId.length > MAX_SHARE_FAVORITE_INTERMEDIATE_CHARS ||
        providerId.any(Char::isISOControl)
    ) return invalidSource

    val (md1Ok, md1) = metadata.optionalStrictString("deviceId")
    val (md2Ok, md2) = metadata.optionalStrictString("agentDeviceId")
    val (msOk, metaShare) = metadata.optionalStrictString("shareId")
    val (mmOk, metaMember) = metadata.optionalStrictString("memberId")
    val (mrOk, metaRegion) = metadata.readRegion()
    val (mpOk, metaProvider) = metadata.optionalStrictString("providerId")
    val (miOk, metaId) = metadata.optionalStrictString("id")
    if (!md1Ok || !md2Ok || !msOk || !mmOk || !mrOk || !mpOk || !miOk) return invalidSource
    if (md1 != null && md2 != null && md1 != md2) return invalidSource
    val metaDevice = md1 ?: md2

    val explicitFromId = if (providerId.hasReservedPrefix()) {
        parseEncodedSource(providerId, MAX_SHARE_FAVORITE_INTERMEDIATE_CHARS) ?: return invalidSource
    } else null

    val explicitFromMeta = if (metadata.hasNonNull("favoriteSource")) {
        when (val raw = metadata.opt("favoriteSource")) {
            is String -> parseEncodedSource(raw, MAX_SHARE_FAVORITE_INTERMEDIATE_CHARS) ?: return invalidSource
            is JSONObject -> parseMetadataSourceObject(providerId, raw) ?: return invalidSource
            else -> return invalidSource
        }
    } else null

    if (explicitFromId != null && explicitFromMeta != null && explicitFromId.wireId != explicitFromMeta.wireId) {
        return invalidSource
    }
    val explicit = explicitFromMeta ?: explicitFromId
    if (explicit != null) {
        when (explicit.kind) {
            "model-group" -> {
                if (providerId != MODEL_GROUP_FAVORITE_PROVIDER_ID || metaDevice != null || metaShare != null || metaMember != null) {
                    return invalidSource
                }
            }
            "agent-device" -> {
                val inner = explicit.inner ?: return invalidSource
                if (explicitFromId == null && !matchesProvider(providerId, inner, explicit.deviceId)) return invalidSource
                if (metaDevice != null && explicit.deviceId != metaDevice) return invalidSource
                if (metaShare != null || metaMember != null) return invalidSource
                if (metaProvider != null && metaProvider != inner && metaProvider != providerId) return invalidSource
                if (metaId != null && metaId != inner && metaId != providerId) return invalidSource
            }
            "provider-share" -> {
                val inner = explicit.inner ?: return invalidSource
                if (explicitFromId == null && !matchesProvider(providerId, inner, null)) return invalidSource
                if (metaShare != null && explicit.shareId != metaShare) return invalidSource
                if (metaMember != null && explicit.memberId != metaMember) return invalidSource
                if (metaRegion != null && explicit.region != metaRegion) return invalidSource
                if (metaDevice != null && !metaDevice.startsWith("share:")) return invalidSource
                if (metaProvider != null && metaProvider != inner && metaProvider != providerId) return invalidSource
                if (metaId != null && metaId != inner && metaId != providerId) return invalidSource
            }
        }
        return FavoriteSource(explicit.wireId)
    }

    val declared = metaProvider ?: metaId
    if (metaProvider != null && metaId != null && metaProvider != metaId && metaId != providerId) return invalidSource
    val isShare = metaShare != null || metaMember != null || metaDevice?.startsWith("share:") == true
    if (isShare) {
        if (metaDevice != null && !metaDevice.startsWith("share:")) return invalidSource
        val inner = declared ?: providerId
        if (metaShare == null || metaMember == null || metaRegion == null) return invalidSource
        if (!matchesProvider(providerId, inner, null)) return invalidSource
        val source = buildShareSource(metaShare, metaMember, inner, metaRegion) ?: return invalidSource
        return FavoriteSource(source.wireId)
    }

    if (metaDevice != null) {
        val inner = declared?.let { pluginBaseAndHost(it)?.first ?: it }
            ?: pluginBaseAndHost(providerId)?.first
            ?: providerId
        if (!matchesProvider(providerId, inner, metaDevice)) return invalidSource
        val source = buildDeviceSource(metaDevice, inner) ?: return invalidSource
        return FavoriteSource(source.wireId)
    }

    if (declared != null && declared != providerId) return invalidSource
    if (providerId.startsWith("acp-plugin:") && !isLocalPlugin(providerId)) return invalidSource
    if (!providerId.validSegment()) return invalidSource
    return null
}
