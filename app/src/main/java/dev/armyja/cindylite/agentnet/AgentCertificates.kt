package dev.armyja.cindylite.agentnet

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.net.Computer
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

internal const val AGENT_ORIGIN = "https://agent-net.cindy.app"
internal const val AGENT_PATH = "/api/agent-net"
private const val MAX_LIFETIME = 14L * 86_400_000
private val identifier = Regex("[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}")
private val mobilePlatforms = setOf("android", "ios", "harmony", "harmonyos", "ipados")

data class AgentPeer(val computer: Computer, val key: String, val expiresAt: Long)

/** Only desktop entries carry the credentials required to open a tunnel. */
internal class AgentDirectory(val peers: List<AgentPeer>, val phones: List<Computer>)

internal fun agentBase64(bytes: ByteArray): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

internal fun checkTrust(valid: Boolean) {
    if (!valid) throw IOException(tr(R.string.lite_agent_identity_error))
}

internal fun encodedBytes(value: String, count: Int): Boolean = runCatching {
    if (value.length != (count * 8 + 5) / 6) return false
    val bytes = Base64.getUrlDecoder().decode(value)
    bytes.size == count && agentBase64(bytes) == value
}.getOrDefault(false)

private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())

// Sign the literal compact JSON array. Android's JSON writer escapes '/', whereas
// the wire format requires a literal slash in the domain separator and API path.
private fun wire(vararg parts: Any): String = JSONArray(parts.toList()).toString().replace("\\/", "/")

internal fun identitySlot(subject: String): String {
    checkTrust(identifier.matches(subject))
    val scope = wire("cindy-agent-net/mobile-official-vault/2", wire("global", subject), AGENT_ORIGIN)
    return digest(scope).joinToString("") { "%02x".format(it) }
}

internal class AgentCertificate(
    val root: String,
    val json: String,
    val networkId: String,
    val subject: String,
    val deviceId: String,
    val signingKey: String,
    val transportKey: String,
    val issuedAt: Long,
    val expiresAt: Long
)

private fun JSONObject.checkedId(name: String): String =
    (opt(name) as? String)?.takeIf(identifier::matches) ?: throw IOException(tr(R.string.lite_agent_id))

private fun JSONObject.millis(name: String): Long {
    val value = opt(name)
    checkTrust(value is Long || value is Int)
    return (value as Number).toLong().also { checkTrust(it in 0..9_007_199_254_740_991L) }
}

/** Ed25519 verification and signing run in the same native ring engine as peer authentication. */
internal class AgentProof(
    private val device: String,
    private val subject: String,
    private val command: (String, JSONObject) -> Any?
) {
    private val identity = command("identity", JSONObject()) as? JSONObject
        ?: throw IOException(tr(R.string.lite_agent_local_identity))
    private val signing = identity.optString("signingKey")
    private val transport = identity.optString("transportKey")

    init {
        checkTrust(identity.opt("deviceId") == device && identifier.matches(device))
        checkTrust(encodedBytes(signing, 32) && encodedBytes(transport, 32))
        checkTrust(identifier.matches(subject))
    }

    private fun sign(text: String): String {
        val result = command("sign", JSONObject().put("text", text)) as? String
        return result?.takeIf { encodedBytes(it, 64) } ?: throw IOException(tr(R.string.lite_agent_sign))
    }

    fun enrollment(name: String): JSONObject {
        val label = name.trim().take(64)
        return JSONObject().put("deviceId", device).put("name", label)
            .put("signingKey", signing).put("transportKey", transport)
            .put("signature", sign(wire("cindy-agent-net/enroll/2", device, signing, transport, label)))
            .put("reportRevocation", true)
    }

    private fun verify(root: String, cert: JSONObject, now: Long): AgentCertificate {
        checkTrust(encodedBytes(root, 32) && cert.length() == 11 && cert.opt("v") == 2)
        val network = cert.checkedId("networkId")
        val id = cert.checkedId("deviceId")
        val role = cert.checkedId("role")
        val serial = cert.checkedId("serial")
        checkTrust(network.startsWith("account:") && cert.opt("subject") == subject)
        checkTrust(role == "owner" || role == "member")
        val issued = cert.millis("issuedAt")
        val expiry = cert.millis("expiresAt")
        checkTrust(issued <= now + 30_000 && expiry - issued in 1..MAX_LIFETIME)
        val sigKey = cert.optString("signingKey")
        val peerKey = cert.optString("transportKey")
        val signature = cert.optString("signature")
        checkTrust(encodedBytes(sigKey, 32) && encodedBytes(peerKey, 32) && encodedBytes(signature, 64))
        val text = wire("cindy-agent-net/certificate/2", 2, network, subject, id, sigKey, peerKey,
            role, issued, expiry, serial)
        checkTrust(command("verify", JSONObject().put("key", root).put("text", text)
            .put("signature", signature)) == true)
        return AgentCertificate(root, cert.toString(), network, subject, id, sigKey, peerKey, issued, expiry)
    }

    /** Expired local credentials may be read only to renew them under the same trust anchor. */
    fun local(value: JSONObject, now: Long, previous: AgentCertificate? = null, stored: Boolean = false): AgentCertificate {
        val root = value.optString("rootPublicKey")
        if (previous != null) checkTrust(root == previous.root)
        val json = value.optJSONObject("certificate") ?: throw IOException(tr(R.string.lite_agent_certificate))
        val cert = verify(root, json, now)
        checkTrust(cert.deviceId == device && cert.signingKey == signing && cert.transportKey == transport)
        if (previous != null) checkTrust(previous.networkId == cert.networkId && cert.issuedAt >= previous.issuedAt)
        if (!stored) checkTrust(cert.expiresAt > now)
        return cert
    }

    fun signedGet(path: String, local: AgentCertificate, now: Long, instance: String? = null): Request {
        checkTrust(path == "$AGENT_PATH/directory" || path == "$AGENT_PATH/ws")
        checkTrust(now < local.expiresAt && now >= local.issuedAt - 30_000)
        val random = command("random", JSONObject()) as? String
        if (random == null || !encodedBytes(random, 32)) throw IOException(tr(R.string.lite_agent_request))
        val nonce = random.take(24)
        val signed = sign(wire("cindy-agent-net/request/2", "GET", path, agentBase64(digest("")), now, nonce))
        val proof = JSONObject().put("at", now).put("nonce", nonce).put("signature", signed)
        val auth = JSONObject().put("certificate", JSONObject(local.json)).put("proof", proof)
        return Request.Builder().url(AGENT_ORIGIN + path)
            .header("Authorization", "AgentNet " + agentBase64(auth.toString().toByteArray()))
            .header("Cache-Control", "no-store")
            .apply { if (instance != null) header("x-agent-net-instance", instance) }
            .build()
    }

    fun peers(message: JSONObject, local: AgentCertificate, now: Long, webSocket: Boolean): List<AgentPeer> =
        directory(message, local, now, webSocket).peers

    fun directory(message: JSONObject, local: AgentCertificate, now: Long, webSocket: Boolean): AgentDirectory {
        checkTrust(now < local.expiresAt && now >= local.issuedAt - 30_000)
        if (!webSocket || message.has("rootPublicKey")) checkTrust(message.opt("rootPublicKey") == local.root)
        if (message.has("networkId")) checkTrust(message.opt("networkId") == local.networkId)
        if (webSocket) {
            when (message.opt("type")) {
                "hello" -> checkTrust(message.opt("deviceId") == device && message.opt("protocolVersion") == 2)
                "directory" -> Unit
                else -> throw IOException(tr(R.string.lite_agent_directory_update))
            }
        }
        // Ignore all guest grants. Only a current, root-signed certificate within
        // this account can supply a desktop key. Revoked devices disappear here.
        val rows = message.optJSONArray("devices") ?: throw IOException(tr(R.string.lite_agent_directory))
        checkTrust(rows.length() <= 256)
        val seenIds = HashSet<String>()
        val seenKeys = HashSet<String>()
        val computers = mutableListOf<AgentPeer>()
        val phones = mutableListOf<Computer>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: throw IOException(tr(R.string.lite_agent_device))
            val cert = verify(local.root, row.optJSONObject("certificate")
                ?: throw IOException(tr(R.string.lite_agent_missing_certificate)), now)
            checkTrust(cert.networkId == local.networkId && seenIds.add(cert.deviceId))
            if (cert.deviceId == device) {
                checkTrust(cert.transportKey == transport && cert.signingKey == signing && cert.expiresAt > now)
                continue
            }
            // The directory retains offline devices after their certificate expired.
            if (cert.expiresAt <= now) continue
            checkTrust(cert.transportKey != transport && seenKeys.add(cert.transportKey))
            // Older Cindy clients omit the app field.
            if (!row.isNull("app") && row.opt("app") != "cindy") continue
            val platform = (row.opt("platform") as? String).orEmpty().trim().lowercase()
            val mobile = platform in mobilePlatforms
            val name = (row.opt("name") as? String)?.trim().orEmpty()
                .ifBlank { (row.opt("selfName") as? String).orEmpty().ifBlank { platform.ifBlank { tr(R.string.lite_computer) } } }
            val computer = Computer(cert.deviceId, name, platform, row.opt("online") == true,
                !mobile && row.opt("remoteControlEnabled") == true, row.opt("busy") == true)
            if (mobile) phones.add(computer)
            else computers.add(AgentPeer(computer, cert.transportKey, cert.expiresAt))
        }
        if (device !in seenIds) throw IOException(tr(R.string.lite_agent_removed))
        return AgentDirectory(
            peers = computers.sortedByDescending { it.computer.online && it.computer.enabled },
            phones = phones.sortedByDescending { it.online }
        )
    }
}
