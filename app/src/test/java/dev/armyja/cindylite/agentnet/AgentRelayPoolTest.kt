package dev.armyja.cindylite.agentnet

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AgentRelayPoolTest : LocalizedTest() {
    private val scheduler = TestCoroutineScheduler()
    private val pool = AgentRelayPool(StandardTestDispatcher(scheduler)) { scheduler.currentTime }
    private val scope = RelayIdentity("account", "network", "phone", "root", "signing", "transport")
    private val sockets = mutableListOf<Wire>()

    private class Wire(val listener: WebSocketListener) : WebSocket {
        val commands = mutableListOf<String>()
        val packets = mutableListOf<ByteString>()
        var stopped = false
        var cancelled = false

        override fun request(): Request = error("test sockets never open an HTTP connection")
        override fun queueSize() = 0L
        override fun send(text: String) = commands.add(JSONObject(text).getString("type"))
        override fun send(bytes: ByteString) = packets.add(bytes)
        override fun close(code: Int, reason: String?): Boolean {
            stopped = true
            return true
        }
        override fun cancel() { cancelled = true }
        fun hello(device: String = "phone") {
            listener.onMessage(this, """{"type":"hello","relayProbe":true,"protocolVersion":2,"deviceId":"$device"}""")
        }
        fun directory(revoked: String) {
            listener.onMessage(this, JSONObject().put("type", "directory").put("revoked", revoked).toString())
        }
        fun receive(id: String, text: String) {
            listener.onMessage(this, AgentDatagrams.wrap(id, text.toByteArray()))
        }
    }

    private class Peer(val id: String) {
        var current = true
        var started = 0
        val checks = mutableListOf<Pair<String, Boolean>>()
        val failures = mutableListOf<Throwable>()
        val received = mutableListOf<String>()
        lateinit var send: (ByteArray) -> Unit
        val port = RelayPort(id, check = {
            if (!current) throw IOException("owner changed")
        }, verify = { data, latest ->
            checks.add(data.getString("type") to latest)
            if (latest && data.optString("revoked") == id) throw LinkError("ACCESS_REVOKED")
        }, start = { callback ->
            send = callback
            started++
        }, receive = { received.add(it.decodeToString()) }, fail = { failures.add(it) })
    }

    private fun attach(peer: Peer, identity: RelayIdentity = scope, expires: Long = 1_000_000) {
        pool.attach(identity, "Phone", expires, peer.port) { listener -> Wire(listener).also { sockets.add(it) } }
    }

    @Test fun concurrentJoinsShareOneHelloPresenceAndHeartbeatButRouteEachPacketToOnePeer() {
        val a = Peer("pc")
        val b = Peer("pc/work")
        attach(a)
        attach(b)
        val wire = sockets.single()
        wire.receive(a.id, "before hello")
        wire.hello()
        assertNotNull(a.port.uplink)
        assertSame(a.port.uplink, b.port.uplink)
        wire.receive(a.id, "one")
        wire.receive(b.id, "two")
        wire.receive("other", "ignore")
        wire.listener.onMessage(wire, AgentDatagrams.wrap(a.id, byteArrayOf(1)).substring(0, 4))
        assertEquals(listOf("one"), a.received)
        assertEquals(listOf("two"), b.received)
        assertEquals(listOf("hello" to true), a.checks)
        assertEquals(a.checks, b.checks)
        b.send("out".toByteArray())
        val outbound = wire.packets.single()
        assertEquals("out", AgentDatagrams.unpack(b.id, outbound).single().decodeToString())
        assertTrue(AgentDatagrams.unpack(a.id, outbound).isEmpty())
        scheduler.advanceTimeBy(25_001)
        assertEquals(listOf("presence", "relay-probe"), wire.commands)
        wire.listener.onMessage(wire, """{"type":"relay-pong"}""")
        scheduler.advanceTimeBy(15_001)
        assertFalse(wire.stopped)
        assertTrue(a.failures.isEmpty() && b.failures.isEmpty())
        pool.detach(scope, a.port)
        assertFalse(wire.stopped)
        wire.receive(a.id, "late")
        wire.receive(b.id, "still active")
        assertEquals(listOf("one"), a.received)
        assertEquals(listOf("two", "still active"), b.received)
        pool.detach(scope, b.port)
        assertTrue(wire.stopped)
        scheduler.advanceUntilIdle()
        assertEquals(2, wire.commands.size)
    }

    @Test fun lateJoinVerifiesHelloAndNewestDirectoryWithItsOwnAccountAndRevocationIsLocal() {
        val a = Peer("a")
        val b = Peer("b")
        attach(a)
        val wire = sockets.single()
        wire.hello()
        wire.directory("b")
        wire.directory("c")
        attach(b)
        val c = Peer("c")
        attach(c)
        assertEquals(listOf("hello" to false, "directory" to true), b.checks)
        assertEquals(b.checks, c.checks)
        assertEquals(0, c.started)
        assertEquals("ACCESS_REVOKED", (c.failures.single() as LinkError).code)
        assertEquals(1, b.started)
        assertEquals(1, a.started)
        pool.detach(scope, a.port)
        a.current = false
        wire.directory("a")
        assertEquals(3, a.checks.size)
        assertTrue(b.failures.isEmpty())
        wire.receive("b", "alive")
        assertEquals(listOf("alive"), b.received)
        wire.directory("b")
        assertEquals("ACCESS_REVOKED", (b.failures.single() as LinkError).code)
        assertTrue(wire.stopped)
        assertFalse(b.port.ready)
        assertEquals(listOf("presence"), wire.commands)
    }

    @Test fun newSocketWithSameIdentityHasADifferentGeneration() {
        val first = Peer("pc")
        attach(first)
        sockets.single().hello()
        val generation = requireNotNull(first.port.uplink)
        pool.detach(scope, first.port)
        val replacement = Peer("pc")
        attach(replacement)
        sockets.last().hello()
        assertNotSame(generation, requireNotNull(replacement.port.uplink))
        pool.detach(scope, replacement.port)
    }

    @Test fun duplicatePeerAndLateCloseCannotReplaceTheCurrentChannel() {
        val first = Peer("a")
        val duplicate = Peer("a")
        attach(first)
        val old = sockets.single()
        val error = runCatching { attach(duplicate) }.exceptionOrNull()
        assertEquals("LINK_NOT_OPEN", (error as LinkError).code)
        pool.detach(scope, duplicate.port)
        assertFalse(old.cancelled)
        pool.detach(scope, first.port)
        assertTrue(old.cancelled)
        attach(duplicate)
        val current = sockets.last()
        current.hello()
        old.hello()
        old.listener.onFailure(old, IOException(), null)
        pool.detach(scope, first.port)
        assertTrue(duplicate.port.ready)
        assertTrue(duplicate.failures.isEmpty())
        assertTrue(old.commands.isEmpty())
        assertFalse(current.stopped)
        pool.detach(scope, duplicate.port)
    }

    @Test fun changedOwnerCannotSendOrReceiveAfterAnotherHandleAttachesToSameDesktop() {
        val a = Peer("a")
        val b = Peer("b")
        attach(a)
        attach(b)
        val wire = sockets.single()
        wire.hello()
        a.current = false
        wire.receive(a.id, "discard")
        assertTrue(a.received.isEmpty())
        assertTrue(a.failures.single() is IOException)
        assertFalse(a.port.ready)
        val replacement = Peer(a.id)
        attach(replacement)
        // Even restoring the previous owner must not revive the old tunnel.
        a.current = true
        assertThrows(LinkError::class.java) { a.send(byteArrayOf(1)) }
        assertFalse(pool.detach(scope, a.port))
        wire.receive(a.id, "new")
        assertEquals(listOf("new"), replacement.received)
        assertTrue(wire.packets.isEmpty())
        assertTrue(b.port.ready)
        pool.detach(scope, replacement.port)
        pool.detach(scope, b.port)
    }

    @Test fun incorrectHelloDeviceFailsEveryWaitingPeerBeforeAnyTunnelOrPresenceStarts() {
        val peers = listOf(Peer("a"), Peer("b"))
        peers.forEach { attach(it) }
        val wire = sockets.single()
        wire.hello(device = "other-phone")
        assertTrue(wire.cancelled)
        assertTrue(wire.commands.isEmpty())
        for (client in peers) {
            assertEquals("VERSION_MISMATCH", (client.failures.single() as LinkError).code)
            assertEquals(0, client.started)
        }
    }

    @Test fun identityChangesNeverBorrowAnExistingSignedSocket() {
        val identities = listOf(scope, scope.copy(owner = "other"), scope.copy(networkId = "else"),
            scope.copy(deviceId = "newphone"), scope.copy(root = "other"), scope.copy(signingKey = "new"),
            scope.copy(transportKey = "different"))
        val clients = identities.mapIndexed { index, key -> Peer("peer-$index").also { attach(it, key) } }
        assertEquals(identities.size, sockets.size)
        for ((index, key) in identities.withIndex()) {
            sockets[index].hello(key.deviceId)
            assertEquals(1, clients[index].started)
            pool.detach(key, clients[index].port)
        }
        assertTrue(sockets.all { it.stopped })
    }

    @Test fun heartbeatTimeoutEndsAllPortsOnceWithoutReconnectingOrReplaying() {
        val peers = listOf(Peer("a"), Peer("b"))
        peers.forEach { attach(it) }
        val wire = sockets.single()
        wire.hello()
        peers.first().send(byteArrayOf(1))
        scheduler.advanceTimeBy(40_001)
        wire.listener.onFailure(wire, IOException(), null)
        assertTrue(wire.stopped)
        for (client in peers) {
            assertEquals("TIMEOUT", (client.failures.single() as LinkError).code)
            assertFalse(client.port.ready)
            assertThrows(LinkError::class.java) { client.send(byteArrayOf(2)) }
        }
        assertEquals(1, sockets.size)
        assertEquals(1, wire.packets.size)
    }

    @Test fun leavingBeforeHelloDoesNotInvalidateOthersOrExtendTheSignedLifetime() {
        val first = Peer("a")
        val second = Peer("b")
        attach(first, expires = 20_000)
        attach(second)
        pool.detach(scope, first.port)
        first.current = false
        val wire = sockets.single()
        wire.hello()
        assertTrue(first.checks.isEmpty())
        assertTrue(second.port.ready)
        scheduler.advanceTimeBy(25_001)
        assertTrue(wire.stopped)
        assertTrue(second.failures.single() is IOException)
        assertFalse(second.port.ready)
        assertEquals(listOf("presence"), wire.commands)
    }
}
