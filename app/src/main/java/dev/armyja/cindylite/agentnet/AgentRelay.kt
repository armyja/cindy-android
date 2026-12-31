package dev.armyja.cindylite.agentnet

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.BuildConfig
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** AgentNet v2 TLS relay. Only the authenticated peer tunnel sees application frames. */
internal class AgentRelay(
    private val account: AgentAccount,
    private val peer: AgentPeer,
    private val name: String,
    private val onFrame: (String) -> Unit,
    private val onReady: () -> Unit,
    private val fail: (Throwable) -> Unit
) : WebSocketListener(), AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean()
    private val peerId = peer.computer.id
    private val tunnel = AgentTunnel(account.engine, peer, account.deviceId, name)
    @Volatile private var socket: WebSocket? = null
    @Volatile private var accepted = false
    @Volatile private var expires = minOf(account.expiresAt, peer.expiresAt)
    @Volatile private var waitingForPong = false

    fun start(http: OkHttpClient) {
        socket = http.newWebSocket(account.upgrade(), this)
        if (closed.get()) socket?.cancel()
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (closed.get()) return
        try {
            if (text.length > 1024 * 1024) throw LinkError("PAYLOAD_TOO_LARGE")
            val msg = JSONObject(text)
            when (msg.optString("type")) {
                "relay-pong" -> { waitingForPong = false; return }
                "reconnect" -> throw LinkError("NOT_CONNECTED")
                "hello" -> if (accepted || msg.optInt("protocolVersion") != 2 ||
                    msg.optString("deviceId") != account.deviceId) throw LinkError("VERSION_MISMATCH")
                "directory" -> if (!accepted) throw LinkError("VERSION_MISMATCH")
                else -> throw IOException(tr(R.string.lite_agent_control))
            }
            val selected = account.verifiedPeers(msg).singleOrNull { it.computer.id == peerId }
                ?: throw LinkError("ACCESS_REVOKED")
            if (selected.key != peer.key) throw LinkError("ACCESS_REVOKED")
            if (!selected.computer.online) throw LinkError("DEVICE_OFFLINE")
            if (!selected.computer.enabled) throw LinkError("REMOTE_DISABLED")
            expires = minOf(account.expiresAt, selected.expiresAt)
            if (accepted) return
            accepted = true
            val presence = JSONObject().put("type", "presence").put("remoteControlEnabled", false)
                .put("capabilities", org.json.JSONArray()).put("platform", "android")
                .put("app", "cindy").put("appVersion", BuildConfig.VERSION_NAME)
                .put("busy", false).put("deviceName", name)
            if (!webSocket.send(presence.toString())) throw LinkError("NOT_CONNECTED")
            scope.launch {
                try {
                    tunnel.pump({ packet ->
                        checkExpiry()
                        if (webSocket.queueSize() > 4 * 1024 * 1024 ||
                            !webSocket.send(AgentDatagrams.wrap(peerId, packet))) throw LinkError("NOT_CONNECTED")
                    }, onFrame, onReady)
                } catch (e: Exception) { if (isActive) fail(e) }
            }
            scope.launch {
                try {
                    while (isActive) {
                        delay(25_000)
                        checkExpiry()
                        if (msg.optBoolean("relayProbe")) {
                            waitingForPong = true
                            if (!webSocket.send("""{"type":"relay-probe"}""")) throw LinkError("NOT_CONNECTED")
                            delay(15_000)
                            if (waitingForPong) throw LinkError("TIMEOUT")
                        }
                    }
                } catch (e: Exception) { if (isActive) fail(e) }
            }
        } catch (e: Exception) { fail(e) }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (!accepted || closed.get()) return
        try {
            checkExpiry()
            AgentDatagrams.unpack(peerId, bytes).forEach(tunnel::receive)
        } catch (e: Exception) { fail(e) }
    }

    private fun checkExpiry() {
        if (System.currentTimeMillis() >= expires) throw IOException(tr(R.string.lite_agent_device_expired))
    }

    fun send(frame: String) {
        if (closed.get() || !accepted) throw LinkError("NOT_CONNECTED")
        checkExpiry()
        tunnel.send(frame)
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
        fail(when (code) {
            4410 -> LinkError("ACCESS_REVOKED")
            4429 -> LinkError("RATE_LIMITED")
            4408 -> IOException(tr(R.string.lite_agent_cert_expired))
            else -> LinkError("NOT_CONNECTED")
        })
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        if (!closed.get()) fail(when (response?.code) {
            401, 403 -> LinkError("ACCESS_REVOKED")
            429 -> LinkError("RATE_LIMITED")
            else -> IOException(tr(R.string.lite_agent_relay))
        })
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        scope.cancel()
        socket?.close(1000, null)
    }
}

internal object AgentDatagrams {
    private val idPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}")
    fun wrap(peer: String, packet: ByteArray): ByteString {
        require(peer.matches(idPattern))
        val id = peer.toByteArray(Charsets.US_ASCII)
        val length = 4 + id.size + packet.size
        require(packet.size in 1..65507 && length <= 65536)
        return ByteBuffer.allocate(length).put(1).put(id.size.toByte()).put(id)
            .putShort(packet.size.toShort()).put(packet).array().toByteString()
    }

    fun unpack(peer: String, bytes: ByteString): List<ByteArray> {
        if (bytes.size !in 5..65536 || bytes[0].toInt() != 1) return emptyList()
        val input = bytes.asByteBuffer()
        input.get()
        val idLength = input.get().toInt() and 255
        if (idLength != peer.length || input.remaining() <= idLength) return emptyList()
        for (c in peer) if (input.get().toInt() != c.code) return emptyList()
        val data = ArrayList<ByteArray>()
        while (input.hasRemaining()) {
            if (input.remaining() < 2) return emptyList()
            val len = input.short.toInt() and 65535
            if (len !in 1..65507 || len > input.remaining()) return emptyList()
            data.add(ByteArray(len).also { input.get(it) })
        }
        return data
    }
}
