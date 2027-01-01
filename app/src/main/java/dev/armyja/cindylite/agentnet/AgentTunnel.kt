package dev.armyja.cindylite.agentnet

import dev.armyja.cindylite.BuildConfig
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue

private const val RELAY = 1
private const val DATA: Byte = 0x44
private const val CONTROL: Byte = 0x43
private const val MAX_FRAME = 2 * 1024 * 1024
private const val MAX_PENDING = 8 * 1024 * 1024
private const val CHUNK = 65_536
private const val CONNECT_TIMEOUT_MS = 12_000L
private val encoder = Base64.getUrlEncoder().withoutPadding()
private val decoder = Base64.getUrlDecoder()

/**
 * Single-use, relay-only connection to one verified same-account peer. The caller owns
 * the native engine and runs pump off the UI thread. Only pump makes engine calls.
 */
internal class AgentTunnel(
    private val command: (String, JSONObject) -> Any?,
    private val peer: AgentPeer,
    private val self: String,
    private val name: String,
    private val nativePump: (() -> Long?)? = null,
    private val nanoTime: () -> Long = System::nanoTime
) {
    constructor(engine: NativeEngine, peer: AgentPeer, self: String, name: String) :
        this(engine::command, peer, self, name, engine::pumpHint)

    private val remote = peer.computer.id
    private val address = JSONObject().put("link", RELAY)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val packets = ArrayBlockingQueue<ByteArray>(1024)
    private val streams = mutableMapOf<Long, InboundStream>()

    private class Write(val stream: Long, val bytes: ByteArray, var offset: Int = 0)
    private val writes = ArrayDeque<Write>()
    private var pending = 0
    private var dataStream: Long? = null
    private var active: Long? = null
    private var dialed: Long? = null
    @Volatile private var closing = false

    fun requestClose() { closing = true }

    /** The relay listener has already checked the sender. Lost datagrams are retransmitted. */
    fun receive(datagram: ByteArray) {
        if (datagram.size in 1..1400 && packets.offer(datagram)) wake.trySend(Unit)
    }

    fun send(frame: String) {
        val bytes = encodeFrame(frame)
        synchronized(writes) {
            val stream = dataStream ?: throw LinkError("NOT_CONNECTED")
            if (pending + bytes.size > MAX_PENDING || writes.size >= 256) throw LinkError("BACKPRESSURE")
            writes.addLast(Write(stream, bytes))
            pending += bytes.size
        }
        wake.trySend(Unit)
    }

    suspend fun pump(
        onDatagram: (ByteArray) -> Unit,
        onFrame: (String) -> Unit,
        onReady: () -> Unit
    ): Nothing {
        try {
            val admission = JSONObject().put("key", peer.key).put("link", RELAY).put("relayId", remote)
            command("admit", JSONObject().put("peers", JSONArray().put(admission)))
            val start = nanoTime()
            fun elapsedMs() = (nanoTime() - start) / 1_000_000L
            // For crossed dials both ends prefer the connection initiated by the lower device ID.
            val dialAfterMs = if (self < remote) 0L else 250L
            var ready = false
            while (true) {
                currentCoroutineContext().ensureActive()
                // Arrivals before this point are already in the queues we are about to drain.
                wake.tryReceive()
                val elapsed = elapsedMs()
                if (!ready && elapsed >= CONNECT_TIMEOUT_MS) throw LinkError("TIMEOUT")
                if (active == null && dialed == null && elapsed >= dialAfterMs) {
                    dialed = number("connect", JSONObject().put("key", peer.key).put("address", address))
                }
                for (i in 0 until 128) {
                    val packet = packets.poll() ?: break
                    command("datagram", JSONObject().put("from", address).put("data", encoder.encodeToString(packet)))
                }
                val hint = nativePump?.invoke()
                val hasWork = hint != null && (hint and 1L) != 0L
                var connection: JSONObject? = null
                if (hint == null || hasWork) {
                    // A native turn stashes its work until exactly one poll consumes it.
                    val state = command("poll", JSONObject()) as JSONObject
                    state.getJSONArray("packets").each { packet ->
                        if (packet.getInt("link") == RELAY) onDatagram(decoder.decode(packet.getString("data")))
                    }
                    connection = select(state.getJSONArray("connections"))
                    if (connection != null) read(connection, onFrame)
                }
                val id = active
                if (id != null) {
                    if (flush(id)) continue
                    if (!ready && synchronized(writes) { writes.isEmpty() }) {
                        ready = true
                        onReady()
                    }
                }
                // A poll can change receive windows and deadlines. Ask again before sleeping.
                if (hasWork || packets.isNotEmpty()) continue
                val wait = if (hint != null) {
                    // The native deadline includes delayed ACKs, pacing and retransmission.
                    // A fraction of a millisecond rounds down to zero. Avoid a busy loop.
                    (hint ushr 1).coerceAtLeast(1L)
                } else {
                    val busy = !ready || connection?.optBoolean("unacked") == true ||
                        connection?.getJSONArray("data")?.length() != 0 || synchronized(writes) { writes.isNotEmpty() }
                    if (busy) 10L else 250L
                }
                val timeout = if (ready) wait else {
                    val deadline = if (dialed == null && active == null) dialAfterMs else CONNECT_TIMEOUT_MS
                    minOf(wait, deadline - elapsedMs())
                }
                if (timeout > 0) withTimeoutOrNull(timeout) { wake.receive() }
            }
        } finally {
            // Only the pump owns the native engine. Do not flush abandoned application
            // writes, retry RPCs or wait for a remote ACK during teardown.
            if (closing) active?.let { id ->
                try {
                    command("poll", JSONObject()) // discard any stashed work first
                    if (command("close", JSONObject().put("id", id)) == true) {
                        val final = command("poll", JSONObject()) as JSONObject
                        final.getJSONArray("packets").each { packet ->
                            if (packet.getInt("link") == RELAY) onDatagram(decoder.decode(packet.getString("data")))
                        }
                    }
                } catch (_: Exception) {
                    // A failed or no longer authorized uplink cannot carry a close.
                }
            }
            synchronized(writes) {
                dataStream = null
                writes.clear()
                pending = 0
            }
            packets.clear()
            streams.clear()
            wake.close()
        }
    }

    private fun number(op: String, fields: JSONObject) = (command(op, fields) as Number).toLong()

    private fun select(connections: JSONArray): JSONObject? {
        var outbound: JSONObject? = null
        var inbound: JSONObject? = null
        var current: JSONObject? = null
        connections.each { state ->
            val id = state.getLong("id")
            if (state.getString("remoteKey") != peer.key) throw LinkError("ACCESS_REVOKED")
            if (state.optBoolean("dead") || state.optBoolean("closedByPeer")) return@each
            if (!state.getBoolean("established")) return@each
            if (id == active) current = state
            if (id == dialed) outbound = state else inbound = state
        }
        val chosen = when {
            active != null -> current ?: throw LinkError("NOT_CONNECTED")
            self < remote -> outbound
            else -> inbound ?: outbound
        } ?: return null
        val id = chosen.getLong("id")
        connections.each { state ->
            val other = state.getLong("id")
            if (other != id) command("close", JSONObject().put("id", other))
        }
        if (active == null) {
            active = id
            initialize(id)
        }
        return chosen
    }

    private fun initialize(id: Long) {
        val data = number("openStream", JSONObject().put("id", id))
        val control = number("openStream", JSONObject().put("id", id).put("priority", "interactive"))
        val introduction = JSONObject().put("candidates", JSONArray()).put("dataReset", true)
            .put("pathPreference", "relay").put("relayVia", "websocket")
        val presence = JSONObject().put("deviceId", self).put("deviceName", name)
            .put("app", "cindy").put("appVersion", BuildConfig.VERSION_NAME).put("platform", "android")
            .put("online", true).put("busy", false).put("remoteControlEnabled", false)
            .put("lastSeenAt", System.currentTimeMillis()).put("capabilities", JSONArray())
        val initial = JSONObject().put("v", 1).put("kind", "presence-changed").put("payload", presence)
        synchronized(writes) {
            writes.addLast(Write(control, byteArrayOf(CONTROL) + (introduction.toString() + "\n").toByteArray()))
            writes.addLast(Write(data, byteArrayOf(DATA) + encodeFrame(initial.toString())))
            pending = writes.sumOf { it.bytes.size }
            dataStream = data
        }
    }

    /** A short native write retains the unaccepted suffix. Never resend an accepted prefix. */
    private fun flush(id: Long): Boolean {
        var progressed = false
        repeat(8) {
            val next = synchronized(writes) { writes.firstOrNull() } ?: return progressed
            val end = minOf(next.offset + CHUNK, next.bytes.size)
            val part = if (next.offset == 0 && end == next.bytes.size) next.bytes
                else next.bytes.copyOfRange(next.offset, end)
            val took = number("write", JSONObject().put("id", id).put("stream", next.stream)
                .put("data", encoder.encodeToString(part)))
            if (took == 0L) return progressed
            if (took !in 1..part.size.toLong()) throw LinkError("NOT_CONNECTED")
            synchronized(writes) {
                next.offset += took.toInt()
                pending -= took.toInt()
                if (next.offset == next.bytes.size) writes.removeFirst()
            }
            progressed = true
        }
        return progressed
    }

    private fun read(state: JSONObject, onFrame: (String) -> Unit) {
        val events = state.getJSONArray("events")
        events.each { event ->
            if (event.getString("kind") == "open") {
                val stream = event.getLong("stream")
                if (streams.size >= 8 || stream in streams) throw LinkError("NOT_CONNECTED")
                streams[stream] = InboundStream()
            }
        }
        state.getJSONArray("data").each { chunk ->
            val stream = streams[chunk.getLong("stream")] ?: throw LinkError("NOT_CONNECTED")
            stream.accept(decoder.decode(chunk.getString("data"))) { route(it, onFrame) }
        }
        events.each { event ->
            if (event.getString("kind") == "finish") {
                // DATA may be reset and replaced by the peer, discarding its partial frame.
                val stream = streams.remove(event.getLong("stream"))
                if (stream?.kind == CONTROL) throw LinkError("NOT_CONNECTED")
            }
        }
    }

    private fun route(frame: JSONObject, deliver: (String) -> Unit) {
        if (frame.optInt("v") != 1) throw LinkError("VERSION_MISMATCH")
        if (frame.has("sharedTask") || frame.has("providerShare") || frame.has("deviceShare")) return
        val body = frame.optJSONObject("payload") ?: return
        when (frame.optString("kind")) {
            "presence-changed" -> body.put("deviceId", remote).put("online", true)
            "relay-error" -> {
                if (frame.optString("id").isEmpty()) return
                body.put("dst", remote)
            }
            "link-accept", "invoke-result", "link-close", "push" -> if (frame.optString("dst") != self) return
            "link-open", "invoke" -> {
                if (frame.optString("dst") == self) {
                    val error = JSONObject().put("code", "REMOTE_DISABLED").put("message", "REMOTE_DISABLED")
                        .put("dst", self)
                    send(JSONObject().put("v", 1).put("kind", "relay-error").put("dst", remote)
                        .put("id", frame.opt("id")).put("payload", error).toString())
                }
                return
            }
            else -> return
        }
        // v1 peers omit src. Bind it to the authenticated transport, ignoring any asserted ID.
        deliver(frame.put("src", remote).toString())
    }
}

private inline fun JSONArray.each(action: (JSONObject) -> Unit) {
    for (index in 0 until length()) action(getJSONObject(index))
}

private fun encodeFrame(frame: String): ByteArray {
    val body = frame.toByteArray()
    if (body.size !in 1..MAX_FRAME) throw LinkError("PAYLOAD_TOO_LARGE")
    return ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array()
}

/** Each peer stream has its own marker and length-prefixed UTF-8 envelope sequence. */
private class InboundStream {
    var kind: Byte? = null
        private set
    private val size = ByteBuffer.allocate(4)
    private var body: ByteBuffer? = null

    fun accept(bytes: ByteArray, emit: (JSONObject) -> Unit) {
        if (bytes.isEmpty()) return
        var offset = 0
        if (kind == null) kind = bytes[offset++]
        // No optional session lanes or direct path have been negotiated.
        if (kind == CONTROL) return
        if (kind != DATA) throw LinkError("VERSION_MISMATCH")
        while (offset < bytes.size) {
            val target = body ?: size
            val count = minOf(bytes.size - offset, target.remaining())
            target.put(bytes, offset, count)
            offset += count
            if (target.hasRemaining()) continue
            if (body == null) {
                val length = size.getInt(0)
                size.clear()
                if (length !in 1..MAX_FRAME) throw LinkError("PAYLOAD_TOO_LARGE")
                body = ByteBuffer.allocate(length)
            } else {
                body = null
                emit(JSONObject(target.array().decodeToString(throwOnInvalidSequence = true)))
            }
        }
    }
}
