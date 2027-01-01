package dev.armyja.cindylite.net

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.agentnet.enrollmentRevoked
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class DeviceRegistrationTest : LocalizedTest() {
    @get:Rule val server = MockWebServer()
    private val base by lazy { server.url("/api/device-link").toString() }
    private var now = 0L
    private val registration by lazy {
        DeviceRegistration(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false)
            .retryOnConnectionFailure(false).build(), base) { now }
    }
    private val frames = CopyOnWriteArrayList<JSONObject>()
    private val tokens = mutableListOf<Boolean>()
    private var persisted: JSONObject? = null
    private var current = true

    private fun hello(self: String = "phone", removed: Boolean = false, hang: Boolean = false) {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                frames += JSONObject(text)
                if (removed) webSocket.close(4410, "removed")
                else if (!hang) webSocket.send("""{"v":1,"kind":"hello-ack",
                    "payload":{"deviceId":"$self","serverProtocolVersion":1}}""")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }))
    }

    private fun listed() {
        server.enqueue(MockResponse().setBody("""{"devices":[{"deviceId":"phone","isSelf":true,"platform":"android"}]}"""))
    }

    private fun missing() {
        server.enqueue(MockResponse().setBody("""{"devices":[{"deviceId":"desktop","platform":"linux"}]}"""))
    }

    private suspend fun check(record: JSONObject = JSONObject(), slot: String = "owner") =
        registration.ensure(record, slot, "phone", "Example", { force ->
            tokens += force
            if (force) "rotated" else "fixture"
        }, { if (!current) throw LoginRequired() }, { persisted = it })

    private fun old() = JSONObject().put("certificate", JSONObject())

    @Test fun freshInstallSendsOnlyHelloThenConfirmsListingOnce() = runBlocking {
        hello()
        listed()
        val record = JSONObject()
        check(record)
        check(record)
        check(JSONObject(persisted.toString()))
        assertEquals(2, server.requestCount)
        val greet = server.takeRequest()
        assertEquals("/api/device-link/ws", greet.path)
        assertEquals("Bearer fixture", greet.getHeader("Authorization"))
        assertEquals("/api/device-link/devices", server.takeRequest().path)
        val frame = frames.single()
        assertEquals("hello", frame.getString("kind"))
        assertFalse(frame.has("dst"))
        val body = frame.getJSONObject("payload")
        assertFalse(body.getBoolean("remoteControlEnabled"))
        assertEquals("android", body.getString("platform"))
        assertFalse(body.has("transportAttestation"))
        assertTrue(persisted!!.getBoolean("deviceLinkListed"))
    }

    @Test fun alreadyListedUpgradeDoesNotOpenAWebSocket() = runBlocking {
        listed()
        check(old())
        assertEquals(1, server.requestCount)
        assertEquals("/api/device-link/devices", server.takeRequest().path)
        assertTrue(frames.isEmpty())
        assertTrue(persisted!!.has("certificate"))
    }

    @Test fun missingUpgradeRegistersAndWaitsForDirectoryReplication() = runBlocking {
        missing()
        hello()
        missing()
        listed()
        check(old())
        assertEquals(4, server.requestCount)
        assertEquals(1, frames.size)
        assertNotNull(persisted)
    }

    @Test fun anotherDeviceOrStaleListNeverSetsTheFlag() = runBlocking {
        hello("different")
        assertTrue(runCatching { check() }.exceptionOrNull() is RegistrationPending)
        hello()
        missing()
        missing()
        val record = JSONObject()
        assertTrue(runCatching { check(record) }.exceptionOrNull() is RegistrationPending)
        assertFalse(record.has("deviceLinkListed"))
        assertNull(persisted)
        assertEquals(4, server.requestCount)
    }

    @Test fun removedNeverRejoins() = runBlocking {
        missing()
        hello(removed = true)
        val failure = runCatching { check(old()) }.exceptionOrNull()
        assertTrue(failure is RegistrationRemoved && failure.enrollmentRevoked())
        assertEquals(2, server.requestCount)
        assertNull(persisted)
    }

    @Test fun expiredSessionIsRefreshedOnlyOncePerRequest() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        hello()
        listed()
        check()
        assertEquals(listOf(false, true, false), tokens)
        assertEquals("Bearer fixture", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer rotated", server.takeRequest().getHeader("Authorization"))
        assertEquals(3, server.requestCount)
    }

    @Test fun previouslyEnrolledDeviceCanContinueDuringMembershipOutageWithoutRepeatedChecks() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        check(old())
        check(old())
        assertNull(persisted)
        assertEquals(1, server.requestCount)
        listed()
        check(old(), "different-owner")
        assertNotNull(persisted)
        assertEquals(2, server.requestCount)
    }

    @Test fun cancellationAndStaleOwnerDoNotEnroll() = runBlocking {
        hello(hang = true)
        val start = launch(Dispatchers.IO) { check() }
        assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        start.cancelAndJoin()
        current = false
        assertTrue(runCatching { check() }.exceptionOrNull() is LoginRequired)
        assertNull(persisted)
        assertEquals(1, server.requestCount)
    }
}
