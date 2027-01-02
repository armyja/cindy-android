package dev.armyja.cindylite.net

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.BuildConfig
import dev.armyja.cindylite.agentnet.AgentAccount
import dev.armyja.cindylite.agentnet.AgentRelay
import dev.armyja.cindylite.agentnet.NativeEngine
import dev.armyja.cindylite.tasks.BUDDY_HAND_OVER
import dev.armyja.cindylite.tasks.TaskApi
import dev.armyja.cindylite.tasks.TaskRpc
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

internal const val DEVICE_LINK_BASE = "https://device-link.cindy.app/api/device-link"
private const val VERSION = BuildConfig.VERSION_NAME
private val relayTerminalErrors = setOf("NOT_CONNECTED", "LINK_NOT_OPEN", "ACCESS_REVOKED", "REMOTE_DISABLED", "DEVICE_OFFLINE")
private val remoteTerminalErrors = setOf("ACCESS_REVOKED", "REMOTE_DISABLED", "DEVICE_OFFLINE")

data class Computer(val id: String, val name: String, val platform: String,
                    val online: Boolean, val enabled: Boolean, val busy: Boolean)
data class Push(val channel: String, val data: Any?)
class LoginRequired : IOException(tr(R.string.lite_login_required))
// Some peers with the newer transport do not advertise individual read channels.
// A missing offer and older, nonempty capability sets predate the view reader.
internal fun canReadHistoryView(offer: JSONArray?): Boolean = offer != null &&
    (offer.length() == 0 || (0 until offer.length()).any {
        offer.opt(it) == "history-view-v1" || offer.opt(it) == "transport-ack-v2"
    })

internal fun LinkError.historyViewUnavailable(): Boolean = when (code) {
    "CHANNEL_NOT_ALLOWED", "DEVICE_LINK_CHANNEL_NOT_ALLOWED", "UNSUPPORTED_CAPABILITY" -> true
    "IPC_ERROR" -> message.orEmpty().let {
        it.contains("No handler", ignoreCase = true) || it.contains("not registered", ignoreCase = true) ||
            it.contains("[CHANNEL_NOT_ALLOWED]") || it.contains("[UNSUPPORTED_CAPABILITY]")
    }
    else -> false
}

class LinkError(val code: String, detail: String = "") : IOException(when (code) {
    "RELAY_UNAVAILABLE" -> tr(R.string.lite_agent_relay)
    "DEVICE_OFFLINE" -> tr(R.string.lite_offline)
    "REMOTE_DISABLED" -> tr(R.string.lite_enable_remote)
    "ACCESS_REVOKED", "DEVICE_REVOKED" -> tr(R.string.lite_revoked)
    "VERSION_MISMATCH", "CHANNEL_NOT_ALLOWED" -> tr(R.string.lite_unsupported)
    "PAYLOAD_TOO_LARGE" -> tr(R.string.lite_too_large)
    "RATE_LIMITED" -> tr(R.string.lite_busy_retry)
    "LINK_NOT_OPEN", "NOT_CONNECTED" -> tr(R.string.lite_link_closed)
    "TIMEOUT" -> tr(R.string.lite_link_timeout)
    else -> detail.take(180).ifBlank { tr(R.string.lite_link_failed, code.take(40)) }
})

class Directory(private val http: OkHttpClient, private val token: suspend (Boolean) -> String?,
                private val base: String = DEVICE_LINK_BASE) {
    private suspend fun read(): JSONObject {
        for (refresh in listOf(false, true)) {
            val access = token(refresh) ?: throw LoginRequired()
            currentCoroutineContext().ensureActive()
            val req = Request.Builder().url("$base/devices")
                .header("Authorization", "Bearer $access").header("Cache-Control", "no-store").build()
            withCancellableCall(http, req) { response ->
                if (response.code == 401) return@withCancellableCall null
                if (!response.isSuccessful) throw LinkError("HTTP ${response.code}")
                val source = response.body?.source() ?: throw IOException()
                if (source.request(1_048_577L)) throw LinkError("PAYLOAD_TOO_LARGE")
                JSONObject(source.readUtf8())
            }?.let { return it }
        }
        throw LoginRequired()
    }

    // Check the unfiltered official directory. computers() deliberately omits this phone.
    internal suspend fun listsDevice(device: String): Boolean {
        require(device.isNotBlank())
        val reply = read()
        val rows = reply.getJSONArray("devices")
        for (i in 0 until rows.length()) {
            val id = rows.getJSONObject(i).opt("deviceId") as? String ?: throw IOException()
            if (id == device) return true
        }
        if (reply.optBoolean("partial") || reply.optBoolean("encryptedOnly")) throw IOException()
        return false
    }

    suspend fun computers(): List<Computer> = withContext(Dispatchers.IO) {
        val rows = read().getJSONArray("devices")
        buildList {
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val platform = row.optString("platform").lowercase()
                if (row.optBoolean("isSelf") || platform in listOf("ios","android","harmony","harmonyos")) continue
                val id = row.optString("deviceId")
                if (id.isBlank()) continue
                add(Computer(id, row.optString("name").ifBlank { platform }, platform,
                    row.optBoolean("online"), row.optBoolean("remoteControlEnabled"), row.optBoolean("busy")))
            }
        }.distinctBy { it.id }.sortedByDescending { it.online && it.enabled }
    }
}

/** Each instance owns one socket and one same-account peer. It never replays a write. */
class DeviceLink(
    private val http: OkHttpClient,
    private val self: String,
    private val peer: String,
    private val name: String,
    private val url: String = "$DEVICE_LINK_BASE/ws"
) : WebSocketListener(), TaskRpc {
    private data class Pending(val kind: String, val response: CompletableDeferred<JSONObject>)
    private val pending = ConcurrentHashMap<String, Pending>()
    private val hello = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean()
    @Volatile private var invalidated = false
    @Volatile internal var sessionConsumerActive = false
    /** Stays true across borrower release and local close(); flips false on any error or revocation. */
    internal val pushValid: Boolean get() = !invalidated
    private val ended = CompletableDeferred<Throwable>()
    val events = Channel<Push>(256)
    private class AttentionTap(val handle: (Push, () -> Boolean) -> Unit) {
        var users = 0
        @Volatile var active = true
        val current = { active }
    }
    private var attentionTap: AttentionTap? = null
    internal val companionInbox = SessionInbox()

    /** Overlapping board reads on this account/peer share one observer. A callback posted
     * to Main can check its lease even if this link has since been borrowed again. */
    internal fun addAttentionTap(handler: (Push, () -> Boolean) -> Unit): () -> Unit {
        val tap = synchronized(events) {
            if (closed.get()) return {}
            val shared = attentionTap ?: AttentionTap(handler).also { attentionTap = it }
            shared.users++
            shared
        }
        var released = false
        return {
            synchronized(events) {
                if (!released && attentionTap === tap && --tap.users == 0) {
                    tap.active = false
                    attentionTap = null
                }
                released = true
            }
        }
    }
    @Volatile private var socket: WebSocket? = null
    @Volatile private var linked = false
    internal val isOpen get() = linked && !closed.get()

    @Volatile private var relay: AgentRelay? = null
    @Volatile private var subscribed = false
    @Volatile private var parked = false
    internal val uplink: Any? get() = relay?.uplink

    // Only a short-lived, unsubscribed request may leave its port on the shared relay.
    // Never keep a session's push queue or a pending RPC alive for a later visitor.
    internal fun park(): Boolean = synchronized(events) {
        if (uplink == null || !isOpen || subscribed || pending.isNotEmpty()) return false
        parked = true
        while (events.tryReceive().isSuccess) { /* discard unclaimed pushes */ }
        true
    }

    internal fun resume() { parked = false }

    internal suspend fun retire() {
        if (isOpen) relay?.retire()
    }
    private var modeSigner: NativeEngine? = null

    suspend fun connectEncrypted(account: AgentAccount) = withContext(Dispatchers.IO) {
        val target = account.peers.singleOrNull { it.computer.id == peer } ?: throw LinkError("DEVICE_OFFLINE")
        require(account.deviceId == self)
        val wire = AgentRelay(account, target, name, ::receive, { hello.complete(Unit) }, ::finish)
        relay = wire
        try {
            wire.start(http)
            deadline(25_000) { hello.await() }
            openPeer()
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    suspend fun connect(token: String, signer: NativeEngine? = null) {
        modeSigner = signer
        try {
            greet(token)
            openPeer()
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    /** A hello registers the installation. It has no destination and opens no desktop session. */
    internal suspend fun greet(token: String) {
        currentCoroutineContext().ensureActive()
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        socket = http.newWebSocket(request, this)
        if (closed.get()) socket?.cancel()
        deadline(15_000) { hello.await() }
    }

    @Volatile private var historyView = false
    override fun offersHistoryView() = historyView

    private suspend fun openPeer() {
        val offer = JSONObject().put("controllerName", name).put("protocolVersion", 1)
            .put("appVersion", VERSION).put("capabilities", JSONArray(TaskApi.capabilities))
        val accepted = exchange("link-open", "link-accept", offer)
        historyView = canReadHistoryView(accepted.optJSONArray("capabilities"))
        linked = true
        if (closed.get()) {
            linked = false
            throw ended.await()
        }
    }

    suspend fun monitor(): Nothing {
        subscribed = true
        if (relay != null) throw ended.await()
        while (true) {
            val failure = withTimeoutOrNull(15_000) { ended.await() }
            if (failure != null) throw failure
            write(frame("ping"))
        }
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        if (closed.get()) return webSocket.cancel()
        val payload = JSONObject().put("deviceName", name).put("platform", "android")
            .put("app", "cindy").put("appVersion", VERSION).put("remoteControlEnabled", false)
            .put("busy", false).put("capabilities", JSONArray())
        if (!webSocket.send(frame("hello").put("payload", payload).toString())) finish(LinkError("NOT_CONNECTED"))
    }

    override fun onMessage(webSocket: WebSocket, text: String) = receive(text)

    private fun receive(text: String) {
        if (closed.get() || text.length > 4 * 1024 * 1024) return
        try {
            val env = JSONObject(text)
            if (env.optInt("v") != 1 || env.has("sharedTask") || env.has("providerShare") || env.has("deviceShare")) return
            val body = env.optJSONObject("payload") ?: return
            val id = env.optString("id")
            when (val kind = env.optString("kind")) {
                "hello-ack" -> {
                    if (body.optInt("serverProtocolVersion") != 1 || body.optString("deviceId") != self)
                        finish(LinkError("VERSION_MISMATCH"))
                    else hello.complete(Unit)
                }
                "relay-error" -> {
                    if (body.has("dst") && body.optString("dst") != peer) return
                    val error = LinkError(body.optString("code"))
                    if (!hello.isCompleted) finish(error)
                    else pending[id]?.let { reject(it, error, connection = true) }
                }
                "presence-changed" -> if (body.optString("deviceId") == peer) {
                    if (body.opt("online") == false) finish(LinkError("DEVICE_OFFLINE"))
                    else if (linked && body.opt("remoteControlEnabled") == false)
                        finish(LinkError("REMOTE_DISABLED"))
                }
                else -> {
                    if (env.optString("src") != peer || env.optString("dst") != self) return
                    when (kind) {
                        "invoke-result", "link-accept" -> {
                            val request = pending[id]?.takeIf { it.kind == kind } ?: return
                            if (kind == "invoke-result" && !body.optBoolean("ok")) {
                                val error = body.optJSONObject("error")
                                reject(request, LinkError(error?.optString("code") ?: "IPC_ERROR",
                                    error?.optString("message").orEmpty()), connection = false)
                            } else request.response.complete(body)
                        }
                        "link-close" -> finish(LinkError(when (body.optString("reason")) {
                            "toggle-off" -> "REMOTE_DISABLED"
                            "revoked" -> "ACCESS_REVOKED"
                            else -> "NOT_CONNECTED"
                        }))
                        "push" -> {
                            val push = Push(body.optString("channel"), body.opt("payload"))
                            val tap = synchronized(events) {
                                if (!linked || parked) return@synchronized null
                                val routed = companionInbox.route(push)
                                if (!routed) events.trySend(push)
                                if (routed || sessionConsumerActive) null
                                else attentionTap?.takeIf { isAttentionPushChannel(push.channel) }
                            }
                            if (tap != null && tap.active) tap.handle(push, tap.current)
                        }
                    }
                }
            }
        } catch (_: org.json.JSONException) { /* Ignore malformed frames. */ }
    }

    // A late reply to an already completed operation cannot invalidate the current link.
    // Only transport/relay errors may retire the tunnel; operation errors (including
    // provider errors that happen to use transport-like names) stay request-local.
    private fun reject(request: Pending, error: LinkError, connection: Boolean) {
        if (request.response.isCompleted) return
        val terminal = if (connection) relayTerminalErrors else remoteTerminalErrors
        if (error.code in terminal) finish(error)
        else request.response.completeExceptionally(error)
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
        finish(when {
            code == 4401 -> LoginRequired()
            code == 4410 -> LinkError("ACCESS_REVOKED")
            code == 4429 -> LinkError("RATE_LIMITED")
            code == 4400 && reason.contains("version", ignoreCase = true) -> LinkError("VERSION_MISMATCH")
            else -> LinkError("NOT_CONNECTED")
        })
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        finish(when (response?.code) {
            401 -> LoginRequired()
            403 -> LinkError("ACCESS_REVOKED")
            429 -> LinkError("RATE_LIMITED")
            else -> LinkError("NOT_CONNECTED")
        })
    }

    override suspend fun invoke(channel: String, args: JSONArray): Any? = withContext(Dispatchers.IO) {
        if (!linked || parked) throw LinkError("LINK_NOT_OPEN")
        if (channel == "device-link:subscribe") subscribed = true
        val payload = JSONObject().put("channel", channel).put("args", args)
            .put("transfer", JSONObject().put("gzip", 1))
        val reply = try {
            exchange("invoke", "invoke-result", payload)
        } catch (e: LinkError) {
            if (channel == "local-db:messages:view" && e.historyViewUnavailable() &&
                e.code != "UNSUPPORTED_CAPABILITY" && !e.message.orEmpty().contains("[UNSUPPORTED_CAPABILITY]")) {
                historyView = false
            }
            throw e
        }
        val encoded = reply.optJSONObject("transfer")?.optString("gzipBase64").orEmpty()
        val value = if (encoded.isBlank()) reply.opt("result") else decodeResult(encoded)
        value.takeUnless { it === JSONObject.NULL }
    }

    private suspend fun exchange(kind: String, expected: String, body: JSONObject): JSONObject {
        val id = UUID.randomUUID().toString()
        if (kind == "link-open") modeSigner?.let { signer ->
            val at = System.currentTimeMillis()
            val statement = JSONArray(listOf("cindy-agent-net/transport-mode/2", 2, self, peer, id, false, at))
                .toString().replace("\\/", "/")
            val signature = signer.command("sign", JSONObject().put("text", statement)) as String
            body.put("transportAttestation", JSONObject().put("v", 2).put("deviceId", self)
                .put("to", peer).put("requestId", id).put("enabled", false).put("at", at).put("signature", signature))
        }
        val waiter = Pending(expected, CompletableDeferred())
        pending[id] = waiter
        try {
            currentCoroutineContext().ensureActive()
            write(frame(kind).put("id", id).put("dst", peer).put("payload", body))
            val timeout = when (body.optString("channel")) {
                BUDDY_HAND_OVER -> 7 * 60_000L
                "maker:regenerate-title", "local-db:messages:view", "local-db:messages:work-details" -> 30_000L
                "maker:session:enable-orca", "maker:worker:create" -> 120_000L
                "maker:worker:dispatch-ui-assignment" -> 65_000L
                else -> 25_000L
            }
            return deadline(timeout) { waiter.response.await() }
        } finally {
            pending.remove(id)
        }
    }

    private suspend fun <T : Any> deadline(ms: Long, block: suspend () -> T): T =
        withTimeoutOrNull(ms) { block() } ?: throw LinkError("TIMEOUT")

    private fun frame(kind: String) = JSONObject().put("v", 1).put("kind", kind)
    private fun write(env: JSONObject) {
        if (closed.get()) throw LinkError("NOT_CONNECTED")
        try {
            relay?.let { it.send(env.toString()); return }
            if (socket?.send(env.toString()) != true) throw LinkError("NOT_CONNECTED")
        } catch (e: Exception) {
            // Backpressure is flow control, not a dead transport. Every other write
            // failure means this tunnel can no longer be reused safely.
            if (e is LinkError && e.code == "BACKPRESSURE") throw e
            val failure = if (e is LinkError) e else LinkError("NOT_CONNECTED", e.message.orEmpty())
            finish(failure)
            throw failure
        }
    }

    fun close() {
        if (linked) socket?.send(frame("link-close").put("dst", peer)
            .put("payload", JSONObject().put("reason", "user")).toString())
        finish(LinkError("NOT_CONNECTED"), normal = true)
    }

    private fun finish(e: Throwable, normal: Boolean = false) {
        if (!closed.compareAndSet(false, true)) return
        if (!normal) invalidated = true
        linked = false
        val interruptedHello = hello.completeExceptionally(e)
        pending.values.forEach { it.response.completeExceptionally(e) }
        synchronized(events) {
            attentionTap?.active = false
            attentionTap = null
        }
        companionInbox.close()
        events.close()
        ended.complete(e)
        relay?.close()
        if (interruptedHello) socket?.cancel() else socket?.close(1000, null)
    }
}

internal fun isAttentionPushChannel(channel: String): Boolean =
    channel == "local-db:sessions:activity" ||
        channel == "maker:interaction-request" ||
        channel == "maker:interaction-dismissed"

internal fun decodeResult(encoded: String): Any? {
    val buffer = ByteArray(8192)
    val result = ByteArrayOutputStream()
    GZIPInputStream(ByteArrayInputStream(Base64.getDecoder().decode(encoded))).use { zip ->
        while (true) {
            val count = zip.read(buffer)
            if (count < 0) break
            if (result.size() + count > 16 * 1024 * 1024) throw LinkError("PAYLOAD_TOO_LARGE")
            result.write(buffer, 0, count)
        }
    }
    return JSONTokener(result.toString("UTF-8")).nextValue()
}
