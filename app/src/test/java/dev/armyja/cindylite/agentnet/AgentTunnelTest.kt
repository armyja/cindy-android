package dev.armyja.cindylite.agentnet

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64

@OptIn(ExperimentalCoroutinesApi::class)
class AgentTunnelTest : LocalizedTest() {
    private val remote = AgentPeer(Computer("z", "Mac", "darwin", true, true, false),
        agentBase64(ByteArray(32) { it.toByte() }), Long.MAX_VALUE)
    private val id = 4_000_000_000L
    private val data = ByteArrayOutputStream()
    private val control = ByteArrayOutputStream()
    private val incoming = mutableListOf<JSONObject>()
    private var key = remote.key
    private var polls = 0
    private var writes = 0
    private var supply: (Int, JSONArray, JSONArray) -> Unit = { _, _, _ -> }

    private fun engine(op: String, fields: JSONObject): Any? = when (op) {
        "admit" -> {
            val peer = fields.getJSONArray("peers").getJSONObject(0)
            assertEquals(remote.key, peer.getString("key"))
            assertEquals("z", peer.getString("relayId"))
            assertEquals(1, peer.getInt("link"))
        }
        "connect" -> {
            assertEquals(remote.key, fields.getString("key"))
            assertEquals(1, fields.getJSONObject("address").getInt("link"))
            id
        }
        "poll" -> {
            val events = JSONArray()
            val chunks = JSONArray()
            supply(++polls, events, chunks)
            val state = JSONObject().put("id", id).put("remoteKey", key).put("established", true)
                .put("dead", polls >= 7).put("events", events).put("data", chunks)
            JSONObject().put("packets", JSONArray()).put("connections", JSONArray().put(state))
        }
        "openStream" -> if (fields.optString("priority") == "interactive") 6 else 4
        "write" -> {
            assertEquals(id, fields.getLong("id"))
            val bytes = Base64.getUrlDecoder().decode(fields.getString("data"))
            assertTrue(bytes.size <= 65_536)
            val accepted = when (++writes) {
                1 -> 0
                2, 4 -> 3
                else -> bytes.size
            }
            val stream = if (fields.getInt("stream") == 4) data else control
            stream.write(bytes, 0, accepted)
            accepted
        }
        else -> error("Unexpected operation $op")
    }

    private suspend fun session(reason: String = "NOT_CONNECTED", ready: (AgentTunnel) -> Unit = {}) {
        val tunnel = AgentTunnel(::engine, remote, "a", "本机")
        try {
            tunnel.pump({ fail() }, { incoming.add(JSONObject(it)) }) { ready(tunnel) }
        } catch (error: LinkError) {
            assertEquals(reason, error.code)
        }
        assertEquals("NOT_CONNECTED", assertThrows(LinkError::class.java) { tunnel.send("closed") }.code)
    }

    @Test fun shortWritesPreserveMarkersLengthsAndUtf8Order() = runTest {
        val text = """{"v":1,"kind":"invoke","dst":"z","payload":{"text":"${"测试".repeat(20_000)}"}}"""
        var opened = 0
        session { tunnel ->
            assertTrue(data.size() > 1 && control.size() > 1)
            tunnel.send(text)
            opened++
        }
        assertEquals(1, opened)
        val line = control.toString("UTF-8")
        assertTrue(line.startsWith("C{") && line.endsWith("}\n"))
        assertEquals("relay", JSONObject(line.drop(1)).getString("pathPreference"))
        val frames = ByteBuffer.wrap(data.toByteArray())
        fun unpack() = ByteArray(frames.int).also { frames.get(it) }.decodeToString()
        assertEquals(0x44, frames.get().toInt())
        val initial = JSONObject(unpack())
        assertEquals("presence-changed", initial.getString("kind"))
        assertFalse(initial.getJSONObject("payload").getBoolean("remoteControlEnabled"))
        assertEquals(text, unpack())
        assertFalse(frames.hasRemaining())
    }

    private fun frame(raw: String): ByteArray {
        val body = raw.toByteArray()
        return ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array()
    }

    private fun JSONArray.chunk(stream: Int, bytes: ByteArray) {
        put(JSONObject().put("stream", stream).put("data", agentBase64(bytes)))
    }

    @Test fun streamBoundariesAreIndependentAndSenderComesFromAuthenticatedConnection() = runTest {
        val envelope = """{"v":1,"kind":"push","src":"other","dst":"a","payload":{"text":"汉字"}}"""
        val push = frame(envelope)
        val other = frame(envelope.replace("\"dst\":\"a\"", "\"dst\":\"guest\""))
        val scoped = frame(envelope.replace("\"v\":1", "\"v\":1,\"sharedTask\":{}"))
        supply = { pass, events, bytes ->
            when (pass) {
                1 -> {
                    for (stream in 1..3) events.put(JSONObject().put("kind", "open").put("stream", stream))
                    bytes.chunk(1, byteArrayOf(0x44, push[0], push[1]))
                    bytes.chunk(2, "C{\"session\":[\"agent-net-session-v1\"]}\n".toByteArray())
                    bytes.chunk(3, byteArrayOf(0x44) + other + scoped)
                }
                2 -> {
                    val split = push.size - 4
                    bytes.chunk(1, push.copyOfRange(2, split))
                    bytes.chunk(3, push + push)
                    bytes.chunk(1, push.copyOfRange(split, push.size))
                }
            }
        }
        session()
        assertEquals(3, incoming.size)
        for (message in incoming) {
            assertEquals("z", message.getString("src"))
            assertEquals("汉字", message.getJSONObject("payload").getString("text"))
        }
    }

    @Test fun oversizedLengthIsRejectedBeforeAllocatingBody() = runTest {
        supply = { _, events, bytes ->
            events.put(JSONObject().put("kind", "open").put("stream", 1))
            bytes.chunk(1, byteArrayOf(0x44, 0x7f, 0x7f, 0x7f, 0x7f))
        }
        session("PAYLOAD_TOO_LARGE") { fail() }
        assertTrue(incoming.isEmpty())
    }

    @Test fun unexpectedTransportIdentityCannotOpenStreams() = runTest {
        key = agentBase64(ByteArray(32))
        session("ACCESS_REVOKED") { fail() }
        assertEquals(0, writes)
    }

    @Test fun idleTurnsSkipJsonAndPendingWritesAndDelayedAcksWakeIndependently() = runTest {
        var turns = 0
        var packets = 0
        var ackAt = Long.MAX_VALUE
        var ready = 0
        supply = { pass, events, bytes ->
            if (pass == 2) {
                events.put(JSONObject().put("kind", "open").put("stream", 2))
                val push = frame("""{"v":1,"kind":"push","dst":"a","payload":{}}""")
                bytes.chunk(2, byteArrayOf(0x44) + push)
            }
        }
        val tunnel = AgentTunnel({ op, fields ->
            if (op == "datagram") {
                packets++
                ackAt = testScheduler.currentTime + 2
                null
            } else engine(op, fields)
        }, remote, "a", "phone", nativePump = {
            turns++
            when {
                polls == 0 -> 1L
                packets == 1 && polls == 1 -> if (testScheduler.currentTime < ackAt) 2L shl 1 else 1L
                else -> 250L shl 1
            }
        })
        val job = launch {
            tunnel.pump({ fail() }, { incoming.add(JSONObject(it)) }) { ready++ }
        }
        testScheduler.runCurrent()
        assertEquals(1, ready)
        val baseline = turns
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertEquals(4, turns - baseline)
        assertEquals(1, polls)

        testScheduler.advanceTimeBy(37)
        val written = data.size()
        tunnel.send("hello")
        testScheduler.runCurrent()
        assertEquals(written + 4 + 5, data.size())
        assertEquals(1, polls)
        tunnel.receive(byteArrayOf(1))
        testScheduler.runCurrent()
        assertEquals(1, packets)
        testScheduler.advanceTimeBy(2)
        assertEquals(1, polls)
        testScheduler.runCurrent()
        assertEquals(2, polls)
        testScheduler.advanceTimeBy(500)
        assertEquals(2, polls)
        assertEquals(1, incoming.size)
        assertEquals(1, ready)
        job.cancelAndJoin()
        assertThrows(LinkError::class.java) { tunnel.send("closed") }
    }

    @Test fun dialAndConnectDeadlinesShortenNativeWaitAndZeroHintsYield() = runTest {
        var dialAt = -1L
        var turns = 0
        val tunnel = AgentTunnel({ op, fields ->
            if (op == "connect") dialAt = testScheduler.currentTime
            engine(op, fields)
        }, remote, "zz", "phone", nativePump = {
            // No work. The native timer is initially less than one millisecond away.
            if (++turns == 1) 0L else 160L shl 1
        }, nanoTime = { testScheduler.currentTime * 1_000_000L })
        val job = launch {
            try {
                tunnel.pump({ fail() }, { fail() }) { fail() }
            } catch (e: LinkError) {
                assertEquals("TIMEOUT", e.code)
                assertEquals(12_000L, testScheduler.currentTime)
            }
        }
        testScheduler.runCurrent()
        assertEquals(1, turns)
        job.join()
        assertEquals(250L, dialAt)
        assertEquals(0, polls)
    }
}
