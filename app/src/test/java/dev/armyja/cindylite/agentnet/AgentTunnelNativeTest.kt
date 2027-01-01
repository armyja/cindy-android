package dev.armyja.cindylite.agentnet

import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.security.SecureRandom

/** Run with the host build of liblite_agentnet on java.library.path. No network or real account. */
class AgentTunnelNativeTest : LocalizedTest() {
    private fun engine(id: String) = NativeEngine(
        agentBase64(ByteArray(32).also(SecureRandom()::nextBytes)), "loopback", id
    )

    private fun peer(engine: NativeEngine): AgentPeer {
        val identity = engine.command("identity") as JSONObject
        val id = identity.getString("deviceId")
        return AgentPeer(Computer(id, id, "desktop", true, true, false),
            identity.getString("transportKey"), Long.MAX_VALUE)
    }

    @Test fun idleNativePumpProvidesADelayWithoutRequestingAnotherPoll() {
        assumeTrue("Host JNI library required", NativeEngine.available)
        engine("idle").use { engine ->
            engine.command("poll")
            repeat(4) {
                val hint = checkNotNull(engine.pumpHint()) { "Rebuild the host JNI library with nativePump" }
                assertEquals(0L, hint and 1L)
                assertTrue((hint ushr 1) in 1L..250L)
            }
        }
    }

    @Test fun normalReleaseSendsNativeCloseWhileTheRelayPortIsStillAttached() {
        assumeTrue("Host JNI library required", NativeEngine.available)
        engine("a").use { one ->
            engine("b").use { two ->
                val phone = AgentTunnel(one, peer(two), "a", "phone")
                val pc = AgentTunnel(two, peer(one), "b", "desktop")
                val atPhone = CompletableDeferred<Unit>()
                val atPc = CompletableDeferred<Unit>()
                val disconnected = CompletableDeferred<String>()
                runBlocking {
                    withTimeout(10_000) {
                        val local = launch(Dispatchers.Default) {
                            phone.pump(pc::receive, { atPhone.complete(Unit) }, {})
                        }
                        val remote = launch(Dispatchers.Default) {
                            try {
                                pc.pump(phone::receive, { atPc.complete(Unit) }, {})
                            } catch (e: LinkError) {
                                disconnected.complete(e.code)
                            }
                        }
                        try {
                            atPhone.await()
                            atPc.await()
                            phone.requestClose()
                            local.cancelAndJoin()
                            // Lost close packets used to leave the peer waiting for the 30 s deadline.
                            assertEquals("NOT_CONNECTED", withTimeout(2_500) { disconnected.await() })
                        } finally {
                            local.cancel()
                            remote.cancel()
                        }
                    }
                }
            }
        }
    }

    @Test fun authenticatedLoopbackSupportsLargeUnicodeFramesAndRejectsIncomingControl() {
        assumeTrue("Host JNI library required", NativeEngine.available)
        engine("a").use { one ->
            engine("b").use { two ->
                val a = AgentTunnel(one, peer(two), "a", "手机")
                val b = AgentTunnel(two, peer(one), "b", "电脑")
                val toA = Channel<JSONObject>(8)
                val toB = Channel<JSONObject>(8)
                val text = "原生安卓 🐳".repeat(20_000)
                runBlocking {
                    withTimeout(12_000) {
                        val left = launch(Dispatchers.Default) {
                            a.pump(b::receive, { toA.trySend(JSONObject(it)) }) {
                                a.send("""{"v":1,"id":"11","kind":"link-open","dst":"b","payload":{}}""")
                            }
                        }
                        val right = launch(Dispatchers.Default) {
                            b.pump(a::receive, { toB.trySend(JSONObject(it)) }) {
                                b.send("""{"v":1,"kind":"push","dst":"a","payload":{"text":"$text"}}""")
                            }
                        }
                        try {
                            val atB = toB.receive()
                            assertEquals("presence-changed", atB.getString("kind"))
                            assertEquals("手机", atB.getJSONObject("payload").getString("deviceName"))
                            assertEquals("presence-changed", toA.receive().getString("kind"))
                            val replies = listOf(toA.receive(), toA.receive()).associateBy { it.getString("kind") }
                            val push = replies.getValue("push")
                            assertEquals("b", push.getString("src"))
                            assertEquals(text, push.getJSONObject("payload").getString("text"))
                            val error = replies.getValue("relay-error")
                            assertEquals("11", error.getString("id"))
                            assertEquals("REMOTE_DISABLED", error.getJSONObject("payload").getString("code"))
                            delay(300) // Pass an idle timer on both engines before sending again.
                            b.send("""{"v":1,"kind":"push","id":"later","dst":"a","payload":{}}""")
                            assertEquals("later", toA.receive().getString("id"))
                            assertTrue(toA.tryReceive().isFailure)
                            assertTrue(toB.tryReceive().isFailure)
                        } finally {
                            left.cancel()
                            right.cancel()
                        }
                    }
                }
            }
        }
    }
}
