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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** The relay accepts just one uplink per network/device. Peer engines and streams stay separate. */
private val sharedRelays = AgentRelayPool()

internal class AgentRelay(
    private val account: AgentAccount,
    private val peer: AgentPeer,
    private val name: String,
    private val onFrame: (String) -> Unit,
    private val onReady: () -> Unit,
    private val fail: (Throwable) -> Unit
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean()
    private val tunnel = AgentTunnel(account.engine, peer, account.deviceId, name)
    val uplink: Any? get() = if (port.ready) port.uplink else null
    @Volatile private var expires = minOf(account.expiresAt, peer.expiresAt)

    private fun checkCurrent() {
        if (closed.get()) throw LinkError("NOT_CONNECTED")
        account.requireCurrent()
        if (System.currentTimeMillis() >= expires) throw IOException(tr(R.string.lite_agent_device_expired))
    }

    private val port = RelayPort(peer.computer.id, ::checkCurrent, verify = { message, latest ->
        val peers = account.verifiedPeers(message)
        // A cached hello establishes the original trust context. Only the newest directory
        // decides whether this particular desktop is still online and authorized.
        if (latest) {
            val selected = peers.singleOrNull { it.computer.id == peer.computer.id }
                ?: throw LinkError("ACCESS_REVOKED")
            if (selected.key != peer.key) throw LinkError("ACCESS_REVOKED")
            if (!selected.computer.online) throw LinkError("DEVICE_OFFLINE")
            if (!selected.computer.enabled) throw LinkError("REMOTE_DISABLED")
            expires = minOf(account.expiresAt, selected.expiresAt)
        }
    }, start = { send ->
        scope.launch {
            try {
                tunnel.pump(send, { text -> checkCurrent(); onFrame(text) }, { checkCurrent(); onReady() })
            } catch (e: Exception) { if (isActive) fail(e) }
        }
    }, receive = tunnel::receive, fail = fail)

    fun start(http: OkHttpClient) {
        checkCurrent()
        sharedRelays.attach(account.relayIdentity, name, account.expiresAt, port) {
            http.newWebSocket(account.upgrade(), it)
        }
        if (closed.get()) sharedRelays.detach(account.relayIdentity, port)
    }

    fun send(frame: String) {
        checkCurrent()
        if (!port.ready) throw LinkError("NOT_CONNECTED")
        tunnel.send(frame)
    }

    /** A normal release can send the native close before the port and engine go away.
     * Failure/revocation uses close() directly and never sends more packets. */
    suspend fun retire() {
        if (!port.ready || closed.get()) return
        tunnel.requestClose()
        scope.coroutineContext.job.cancelAndJoin()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        scope.cancel()
        sharedRelays.detach(account.relayIdentity, port)
    }
}

/** Public identity fields only. An uplink never owns the account or engine that opened it. */
internal data class RelayIdentity(
    val owner: String, val networkId: String, val deviceId: String,
    val root: String, val signingKey: String, val transportKey: String
) {
    override fun toString() = "RelayIdentity"
}

internal class RelayPort(
    val id: String,
    val check: () -> Unit,
    val verify: (message: JSONObject, latest: Boolean) -> Unit,
    val start: (send: (ByteArray) -> Unit) -> Unit,
    val receive: (ByteArray) -> Unit,
    val fail: (Throwable) -> Unit
) {
    @Volatile var ready = false
    @Volatile var uplink: Any? = null
}

internal class AgentRelayPool(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val links = mutableMapOf<RelayIdentity, Uplink>()

    fun attach(identity: RelayIdentity, name: String, expires: Long, port: RelayPort,
               open: (WebSocketListener) -> WebSocket) {
        val link = synchronized(links) {
            val active = links[identity]
            if (active != null) {
                if (active.ports.putIfAbsent(port.id, port) != null) throw LinkError("LINK_NOT_OPEN")
                active
            } else {
                val fresh = Uplink(identity, name, expires)
                fresh.ports[port.id] = port
                fresh.socket = open(fresh)
                links[identity] = fresh
                fresh
            }
        }
        link.join(port)
    }

    fun detach(identity: RelayIdentity, port: RelayPort): Boolean = synchronized(links) {
        val link = links[identity] ?: return false
        if (!link.ports.remove(port.id, port)) return false
        port.ready = false
        if (link.ports.isEmpty()) link.stop()
        true
    }

    private inner class Uplink(
        private val identity: RelayIdentity,
        private val name: String,
        private val expires: Long
    ) : WebSocketListener() {
        val ports = ConcurrentHashMap<String, RelayPort>()
        private val generation = Any()
        lateinit var socket: WebSocket
        private val scope = CoroutineScope(SupervisorJob() + dispatcher)
        private var hello: JSONObject? = null
        private var directory: JSONObject? = null
        @Volatile private var announced = false
        @Volatile private var waitingForPong = false

        // Join and directory messages run on I/O threads, in order, outside the pool's
        // membership lock. Releasing a port never waits for a certificate verification.
        @Synchronized fun join(port: RelayPort) {
            if (!port.ready && hello != null) authorize(port)
        }

        private fun authorize(port: RelayPort) {
            if (ports[port.id] !== port) return
            try {
                if (!port.ready) port.verify(checkNotNull(hello), directory == null)
                directory?.let { port.verify(it, true) }
                port.check()
                if (port.ready || ports[port.id] !== port) return
                checkExpiry()
                if (!announced) {
                    val presence = JSONObject().put("type", "presence").put("remoteControlEnabled", false)
                        .put("capabilities", org.json.JSONArray()).put("platform", "android")
                        .put("app", "cindy").put("appVersion", BuildConfig.VERSION_NAME)
                        .put("busy", false).put("deviceName", name)
                    if (!socket.send(presence.toString())) return failAll(LinkError("NOT_CONNECTED"))
                    announced = true
                    startHeartbeat(checkNotNull(hello).optBoolean("relayProbe"))
                }
                synchronized(links) {
                    if (ports[port.id] !== port) return
                    port.uplink = generation
                    port.ready = true
                }
                port.start { packet ->
                    port.check()
                    checkExpiry()
                    val data = AgentDatagrams.wrap(port.id, packet)
                    // Queueing is non-blocking. A detached sender must never write on a
                    // replacement port, including a rapid reconnect to the same desktop.
                    synchronized(links) {
                        if (ports[port.id] !== port || socket.queueSize() > 4 * 1024 * 1024 ||
                            !socket.send(data)) throw LinkError("NOT_CONNECTED")
                    }
                }
            } catch (error: Exception) { reject(port, error) }
        }

        private fun reject(port: RelayPort, error: Exception) {
            if (detach(identity, port)) port.fail(error)
        }

        private fun checkExpiry() {
            // Renewing another account handle cannot extend this WebSocket's signed grant.
            if (now() >= expires) throw IOException(tr(R.string.lite_agent_device_expired))
        }

        private fun startHeartbeat(probe: Boolean) {
            scope.launch {
                try {
                    while (isActive) {
                        delay(25_000)
                        checkExpiry()
                        for (port in ports.values) {
                            try { port.check() } catch (e: Exception) { reject(port, e) }
                        }
                        if (probe && isActive) {
                            waitingForPong = true
                            if (!socket.send("""{"type":"relay-probe"}""")) throw LinkError("NOT_CONNECTED")
                            delay(15_000)
                            if (waitingForPong) throw LinkError("TIMEOUT")
                        }
                    }
                } catch (e: Exception) { if (isActive) failAll(e) }
            }
        }

        @Synchronized override fun onMessage(webSocket: WebSocket, text: String) {
            if (!current()) return
            try {
                checkExpiry()
                if (text.length > 1024 * 1024) throw LinkError("PAYLOAD_TOO_LARGE")
                val msg = JSONObject(text)
                when (msg.optString("type")) {
                    "relay-pong" -> { waitingForPong = false; return }
                    "reconnect" -> throw LinkError("NOT_CONNECTED")
                    "hello" -> {
                        if (hello != null || msg.optInt("protocolVersion") != 2 ||
                            msg.optString("deviceId") != identity.deviceId) throw LinkError("VERSION_MISMATCH")
                        hello = msg
                    }
                    "directory" -> {
                        if (hello == null) throw LinkError("VERSION_MISMATCH")
                        directory = msg
                    }
                    else -> throw IOException(tr(R.string.lite_agent_control))
                }
                ports.values.toList().forEach(::authorize)
            } catch (e: Exception) { failAll(e) }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val id = AgentDatagrams.source(bytes) ?: return
            val port = ports[id]?.takeIf { it.ready } ?: return
            try {
                checkExpiry()
                port.check()
                AgentDatagrams.unpack(id, bytes).forEach(port.receive)
            } catch (e: Exception) { reject(port, e) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            failAll(when (code) {
                4410 -> LinkError("ACCESS_REVOKED")
                4429 -> LinkError("RATE_LIMITED")
                4408 -> IOException(tr(R.string.lite_agent_cert_expired))
                else -> LinkError("NOT_CONNECTED")
            })
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            failAll(when (response?.code) {
                401, 403 -> LinkError("ACCESS_REVOKED")
                429 -> LinkError("RATE_LIMITED")
                else -> LinkError("RELAY_UNAVAILABLE")
            })
        }

        private fun current() = synchronized(links) { links[identity] === this }

        private fun failAll(error: Exception) {
            val affected = synchronized(links) {
                if (links[identity] !== this) return
                val snapshot = ports.values.toList()
                ports.clear()
                snapshot.forEach { it.ready = false }
                stop()
                snapshot
            }
            affected.forEach { it.fail(error) }
        }

        // Called under the membership lock, and only for the current socket.
        fun stop() {
            links.remove(identity)
            scope.cancel()
            if (announced) socket.close(1000, null) else socket.cancel()
        }
    }
}

internal object AgentDatagrams {
    fun source(bytes: ByteString): String? {
        if (bytes.size !in 5..65536 || bytes[0].toInt() != 1) return null
        val size = bytes[1].toInt() and 255
        if (size !in 1..128 || size + 5 > bytes.size) return null
        return bytes.substring(2, 2 + size).utf8()
    }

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
