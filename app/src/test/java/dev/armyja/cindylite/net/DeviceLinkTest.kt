package dev.armyja.cindylite.net

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.im.streamCompanion
import dev.armyja.cindylite.tasks.TaskApi
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.Proxy
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

class DeviceLinkTest : LocalizedTest() {
    @get:Rule val server = MockWebServer()
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
    private val link by lazy {
        DeviceLink(client, "phone", "computer", "测试手机", server.url("/api/device-link/ws").toString())
    }
    private val incoming = Channel<String>(Channel.UNLIMITED)
    private lateinit var remote: WebSocket
    private val relay = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            remote = webSocket
            incoming.trySend(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            incoming.close()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
            incoming.close(t)
        }
    }

    @After fun close() {
        link.close()
    }

    private fun session(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        server.enqueue(MockResponse().withWebSocketUpgrade(relay))
        withTimeout(8_000, block)
    }

    private suspend fun next(kind: String): JSONObject = JSONObject(incoming.receive()).also {
        assertEquals(1, it.getInt("v"))
        assertEquals(kind, it.getString("kind"))
        if (kind != "hello") assertEquals("computer", it.getString("dst"))
    }

    private fun frame(kind: String, body: String, id: String? = null) =
        JSONObject().put("v", 1).put("kind", kind).put("id", id).put("payload", JSONObject(body))

    private fun fromComputer(kind: String, body: String, id: String? = null) =
        frame(kind, body, id).put("src", "computer").put("dst", "phone")

    private fun send(message: JSONObject) {
        assertTrue(remote.send(message.toString()))
    }

    private suspend fun connect(accept: String = "{}") = coroutineScope {
        val opening = async { link.connect("token") }
        val hello = next("hello").getJSONObject("payload")
        assertEquals("测试手机", hello.getString("deviceName"))
        assertEquals("android", hello.getString("platform"))
        assertEquals("cindy", hello.getString("app"))
        assertFalse(hello.getBoolean("remoteControlEnabled"))
        send(frame("hello-ack", """{"serverProtocolVersion":1,"deviceId":"phone"}"""))
        val open = next("link-open")
        val offer = open.getJSONObject("payload")
        assertEquals(1, offer.getInt("protocolVersion"))
        assertEquals("测试手机", offer.getString("controllerName"))
        assertEquals(hello.getString("appVersion"), offer.getString("appVersion"))
        val capabilities = offer.getJSONArray("capabilities")
        assertTrue((0 until capabilities.length()).any { capabilities.getString(it) == "maker-event-batch-v1" })
        assertTrue(open.getString("id").isNotBlank())
        send(fromComputer("link-accept", accept, open.getString("id")))
        opening.await()
    }

    @Test fun historyUsesTheOfferAndRetiresOnlyUnsupportedChannelsOnThisLink() = session {
        assertFalse(canReadHistoryView(null))
        assertFalse(canReadHistoryView(JSONArray().put("compact-message-history-v1")))
        assertTrue(canReadHistoryView(JSONArray().put("transport-ack-v2")))
        assertTrue(canReadHistoryView(JSONArray()))
        connect("""{"capabilities":["history-view-v1"]}""")
        assertTrue(link.offersHistoryView())
        val read = async { TaskApi(link).history("session") }
        val view = next("invoke")
        assertEquals("local-db:messages:view", view.getJSONObject("payload").getString("channel"))
        send(fromComputer("invoke-result", """{"ok":false,"error":{"code":"CHANNEL_NOT_ALLOWED"}}""", view.getString("id")))
        val retry = next("invoke")
        assertEquals("local-db:messages:list", retry.getJSONObject("payload").getString("channel"))
        send(fromComputer("invoke-result", """{"ok":true,"result":[]}""", retry.getString("id")))
        assertTrue(read.await().messages.isEmpty())
        assertFalse(link.offersHistoryView())
    }

    @Test fun handshakeUsesBearerAndClosingIsIdempotent() = session {
        connect()
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/device-link/ws", request.path)
        assertEquals("Bearer token", request.getHeader("Authorization"))
        link.close()
        link.close()
        assertEquals("user", next("link-close").getJSONObject("payload").getString("reason"))
        assertTrue(incoming.receiveCatching().isClosed)
        assertTrue(link.events.receiveCatching().isClosed)
    }

    @Test fun rejectedUpgradeRequiresLogin() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        val failure = runCatching { link.connect("expired") }.exceptionOrNull()
        assertTrue(failure is LoginRequired)
        assertEquals(1, server.requestCount)
    }

    @Test fun rateLimitedUpgradeIsNotAnAuthenticationFailure() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429))
        val failure = runCatching { link.connect("test") }.exceptionOrNull()
        assertEquals("RATE_LIMITED", (failure as LinkError).code)
    }

    @Test fun helloForAnotherDeviceCannotOpenALink() = session {
        val opening = async { runCatching { link.connect("token") } }
        next("hello")
        send(frame("hello-ack", """{"serverProtocolVersion":1,"deviceId":"other"}"""))
        assertEquals("VERSION_MISMATCH", (opening.await().exceptionOrNull() as LinkError).code)
        assertTrue(incoming.receiveCatching().isClosed)
    }

    @Test fun openingIgnoresOtherPeersAndPropagatesTheRelayRejection() = session {
        val opening = async { runCatching { link.connect("token") } }
        next("hello")
        send(frame("hello-ack", """{"serverProtocolVersion":1,"deviceId":"phone"}"""))
        val id = next("link-open").getString("id")
        send(fromComputer("link-accept", "{}", id).put("src", "other"))
        send(frame("relay-error", """{"code":"REMOTE_DISABLED"}""", id))
        assertEquals("REMOTE_DISABLED", (opening.await().exceptionOrNull() as LinkError).code)
        assertTrue(incoming.receiveCatching().isClosed)
    }

    @Test fun pushesAreScopedToTheSelectedPeerAndProtocol() = session {
        connect()
        fun push(channel: String) = fromComputer("push", """{"channel":"$channel","payload":{"n":9}}""")
        assertTrue(remote.send("not-json"))
        send(push("invalid-version").put("v", 2))
        send(push("wrong-source").put("src", "other"))
        send(push("wrong-destination").put("dst", "other"))
        for (scope in listOf("sharedTask", "providerShare", "deviceShare")) {
            send(push("wrong-scope").put(scope, JSONObject()))
        }
        send(fromComputer("link-close", """{"reason":"revoked"}""").put("src", "other"))
        send(push("valid"))
        val push = link.events.receive()
        assertEquals("valid", push.channel)
        assertEquals(9, (push.data as JSONObject).getInt("n"))
    }

    @Test fun concurrentBoardReadsObserveEachAttentionPushOnceAndRetireTheirLease() = session {
        connect()
        val seen = Channel<Pair<String, () -> Boolean>>(Channel.UNLIMITED)
        fun borrow() = link.addAttentionTap { push, current -> seen.trySend(push.channel to current) }
        suspend fun deliver(channel: String) {
            send(fromComputer("push", """{"channel":"$channel","payload":{"sessionId":"task"}}"""))
            // This second frame can only arrive after the first callback has returned.
            send(fromComputer("push", """{"channel":"unrelated"}"""))
            assertEquals(channel, link.events.receive().channel)
            assertEquals("unrelated", link.events.receive().channel)
        }
        val first = borrow()
        val second = borrow()
        deliver("maker:interaction-request")
        val (channel, current) = seen.receive()
        assertEquals("maker:interaction-request", channel)
        assertTrue(seen.tryReceive().isFailure)
        first()
        first()
        assertTrue(current())
        deliver("local-db:sessions:activity")
        assertEquals("local-db:sessions:activity", seen.receive().first)
        assertTrue(seen.tryReceive().isFailure)
        second()
        assertFalse(current())
        deliver("maker:interaction-dismissed")
        assertTrue(seen.tryReceive().isFailure)
        val last = borrow()
        assertFalse(current())
        deliver("maker:interaction-dismissed")
        val newer = seen.receive().second
        assertTrue(newer())
        link.close()
        assertFalse(newer())
        assertTrue(link.pushValid)
        last()
    }

    @Test fun pushValidSurvivesNormalCloseButNotRevocationAndSkipsSessionOrCompanionDuplicates() = session {
        connect()
        val seen = Channel<String>(Channel.UNLIMITED)
        val release = link.addAttentionTap { push, _ -> seen.trySend(push.channel) }
        suspend fun deliver(channel: String) {
            send(fromComputer("push", """{"channel":"$channel","payload":{"sessionId":"task"}}"""))
            send(fromComputer("push", """{"channel":"unrelated"}"""))
        }

        // Main session consumer suppresses attentionTap while still delivering to events.
        link.sessionConsumerActive = true
        deliver("maker:interaction-request")
        assertEquals("maker:interaction-request", link.events.receive().channel)
        assertEquals("unrelated", link.events.receive().channel)
        assertTrue(seen.tryReceive().isFailure)

        // Detaching session consumer restores single attentionTap delivery.
        link.sessionConsumerActive = false
        deliver("maker:interaction-dismissed")
        assertEquals("maker:interaction-dismissed", seen.receive())
        assertEquals("maker:interaction-dismissed", link.events.receive().channel)
        assertEquals("unrelated", link.events.receive().channel)

        // Normal borrower release + close keeps pushValid true for already-received frames.
        release()
        link.close()
        assertTrue(link.pushValid)
    }

    @Test fun revocationInvalidatesBufferedAttentionFrames() = session {
        connect()
        assertTrue(link.pushValid)
        send(fromComputer("link-close", """{"reason":"revoked"}"""))
        val failure = runCatching { link.monitor() }.exceptionOrNull()
        assertEquals("ACCESS_REVOKED", (failure as LinkError).code)
        assertFalse(link.pushValid)
    }

    @Test fun companionSnapshotBeforeAckAndBoardPushesShareOneConnection() = session {
        connect()
        val actor = CompanionActor("cloud", "bot", "Luna", "computer")
        val texts = Channel<String>(4)
        val visit = launch {
            streamCompanion(actor, "computer", link, link.companionInbox, { true }) { batch ->
                batch.mapNotNull { it.text }.forEach { texts.trySend(it) }
            }
        }
        suspend fun invocation(name: String): String {
            val frame = next("invoke")
            val payload = frame.getJSONObject("payload")
            assertEquals(name, payload.getString("channel"))
            if (name.startsWith("device-link:")) {
                val topics = payload.getJSONArray("args").getJSONObject(0).getJSONArray("topics")
                assertEquals(listOf("session:main"), List(topics.length(), topics::getString))
            }
            return frame.getString("id")
        }
        val rosterId = invocation("maker:remote-resources:list")
        send(fromComputer("invoke-result", """{"ok":true,"result":{"collectionId":"teammates","items":[
            {"ref":{"id":"bot","kind":"bot","collectionId":"teammates"},"display":{"title":"Luna"},
            "links":[{"rel":"conversation","target":{"kind":"session","sessionId":"main"}}]}]}}""", rosterId))
        val registration = invocation("device-link:subscribe")
        fun push(channel: String, session: String, value: String) = fromComputer("push",
            """{"channel":"$channel","payload":{"sessionId":"$session","event":{"type":"text","data":{"text":"$value"}}}}""")
        send(push("maker:event", "main", "wrong").put("src", "unrelated"))
        send(push("maker:session-sync", "main", "snapshot"))
        send(push("maker:event", "task", "other"))
        send(fromComputer("invoke-result", """{"ok":true}""", registration))
        send(push("maker:event", "main", "delta"))
        assertEquals("snapshot", texts.receive())
        assertEquals("delta", texts.receive())
        assertEquals("task", (link.events.receive().data as JSONObject).getString("sessionId"))
        assertTrue(link.events.tryReceive().isFailure)
        visit.cancel()
        val removal = invocation("device-link:unsubscribe")
        send(fromComputer("invoke-result", """{"ok":true}""", removal))
        visit.join()
        assertTrue(link.isOpen)
    }

    @Test fun overlappingInvocationsMatchByIdKindAndPeerAndUnwrapGzip() = session {
        connect()
        val first = async { link.invoke("local-db:sessions:get", JSONArray().put("task")) }
        val request = next("invoke")
        val args = request.getJSONObject("payload")
        assertEquals("local-db:sessions:get", args.getString("channel"))
        assertEquals("task", args.getJSONArray("args").getString(0))
        assertEquals(1, args.getJSONObject("transfer").getInt("gzip"))
        val id = request.getString("id")
        val second = async { link.invoke("local-db:sessions:list", JSONArray()) }
        val otherId = next("invoke").getString("id")
        assertNotEquals(id, otherId)

        val wrong = """{"ok":true,"result":"ignore"}"""
        send(fromComputer("invoke-result", wrong, id).put("src", "other"))
        send(fromComputer("invoke-result", wrong, id).put("dst", "other"))
        send(fromComputer("invoke-result", wrong, "unrelated"))
        send(fromComputer("link-accept", wrong, id))
        send(fromComputer("invoke-result", """{"ok":true,"result":null}""", otherId))
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { it.write("""{"title":"新任务"}""".toByteArray()) }
        val gzip = Base64.getEncoder().encodeToString(bytes.toByteArray())
        send(fromComputer("invoke-result", """{"ok":true,"transfer":{"gzipBase64":"$gzip"}}""", id))
        assertNull(second.await())
        assertEquals("新任务", (first.await() as JSONObject).getString("title"))
    }

    @Test fun remoteAndRelayErrorsRejectOnlyTheirRequests() = session {
        connect()
        val call = async { runCatching { link.invoke("a", JSONArray()) } }
        send(fromComputer("invoke-result", """{"ok":false,"error":{"code":"CHANNEL_NOT_ALLOWED"}}""",
            next("invoke").getString("id")))
        assertEquals("CHANNEL_NOT_ALLOWED", (call.await().exceptionOrNull() as LinkError).code)
        val limited = async { runCatching { link.invoke("b", JSONArray()) } }
        send(frame("relay-error", """{"code":"RATE_LIMITED"}""", next("invoke").getString("id")))
        assertEquals("RATE_LIMITED", (limited.await().exceptionOrNull() as LinkError).code)
        val successful = async { link.invoke("c", JSONArray()) }
        send(fromComputer("invoke-result", """{"ok":true,"result":42}""", next("invoke").getString("id")))
        assertEquals(42, successful.await())
    }

    @Test fun decompressionHasAnIndependentSizeLimit() {
        val bytes = ByteArrayOutputStream()
        val block = ByteArray(8192)
        GZIPOutputStream(bytes).use { zip ->
            repeat(2048) { zip.write(block) }
            zip.write(0)
        }
        val gzip = Base64.getEncoder().encodeToString(bytes.toByteArray())
        val error = assertThrows(LinkError::class.java) { decodeResult(gzip) }
        assertEquals("PAYLOAD_TOO_LARGE", error.code)
    }

    @Test fun disconnectFailsAnOutstandingWriteWithoutReplay() = session {
        connect()
        val write = async { runCatching { link.invoke("maker:input:enqueue", JSONArray().put("once")) } }
        assertEquals("maker:input:enqueue", next("invoke").getJSONObject("payload").getString("channel"))
        assertTrue(remote.close(1001, "going away"))
        assertEquals("NOT_CONNECTED", (write.await().exceptionOrNull() as LinkError).code)
        val after = runCatching { link.invoke("maker:input:enqueue", JSONArray()) }.exceptionOrNull()
        assertEquals("LINK_NOT_OPEN", (after as LinkError).code)
        assertTrue(incoming.receiveCatching().isClosed)
        assertTrue(link.events.receiveCatching().isClosed)
        assertEquals(1, server.requestCount)
    }

    @Test fun revocationEndsTheSession() = session {
        connect()
        send(fromComputer("link-close", """{"reason":"revoked"}"""))
        val failure = runCatching { link.monitor() }.exceptionOrNull()
        assertEquals("ACCESS_REVOKED", (failure as LinkError).code)
        assertTrue(link.events.receiveCatching().isClosed)
    }

    @Test fun invokeRevocationEndsPendingReadsAndTheMonitor() = session {
        connect()
        val first = async { runCatching { link.invoke("local-db:sessions:list", JSONArray()) } }
        val id = next("invoke").getString("id")
        val second = async { runCatching { link.invoke("local-db:recent-workdirs:list", JSONArray()) } }
        next("invoke")
        send(fromComputer("invoke-result", """{"ok":false,"error":{"code":"ACCESS_REVOKED"}}""", id))
        assertEquals("ACCESS_REVOKED", (first.await().exceptionOrNull() as LinkError).code)
        assertEquals("ACCESS_REVOKED", (second.await().exceptionOrNull() as LinkError).code)
        assertEquals("ACCESS_REVOKED", (runCatching { link.monitor() }.exceptionOrNull() as LinkError).code)
        assertTrue(link.events.receiveCatching().isClosed)
    }

    @Test fun relayNotConnectedRetiresTheLinkAndWakesTheMonitor() = session {
        connect()
        val call = async { runCatching { link.invoke("local-db:sessions:get", JSONArray()) } }
        val id = next("invoke").getString("id")
        send(frame("relay-error", """{"code":"NOT_CONNECTED","dst":"computer"}""", id))
        assertEquals("NOT_CONNECTED", (call.await().exceptionOrNull() as LinkError).code)
        assertFalse(link.isOpen)
        assertEquals("NOT_CONNECTED", (runCatching { link.monitor() }.exceptionOrNull() as LinkError).code)
        assertTrue(link.events.receiveCatching().isClosed)
    }

    @Test fun providerOperationErrorsWithTransportNamesStayRequestLocal() = session {
        connect()
        for (code in listOf("LINK_NOT_OPEN", "NOT_CONNECTED")) {
            val call = async { runCatching { link.invoke("provider:call", JSONArray()) } }
            val id = next("invoke").getString("id")
            send(fromComputer("invoke-result", """{"ok":false,"error":{"code":"$code"}}""", id))
            assertEquals(code, (call.await().exceptionOrNull() as LinkError).code)
            assertTrue(code, link.isOpen)
        }
        val nextCall = async { link.invoke("still:works", JSONArray()) }
        val id = next("invoke").getString("id")
        send(fromComputer("invoke-result", """{"ok":true,"result":"ok"}""", id))
        assertEquals("ok", nextCall.await())
        assertTrue(link.isOpen)
    }

    @Test fun staleOrMismatchedRelayConnectionErrorCannotRetireTheLink() = session {
        connect()
        val first = async { link.invoke("first", JSONArray()) }
        val firstId = next("invoke").getString("id")
        send(fromComputer("invoke-result", """{"ok":true,"result":1}""", firstId))
        assertEquals(1, first.await())
        send(frame("relay-error", """{"code":"NOT_CONNECTED","dst":"computer"}""", firstId))
        send(frame("relay-error", """{"code":"NOT_CONNECTED","dst":"computer"}""", "stale-id"))
        val second = async { link.invoke("second", JSONArray()) }
        val secondId = next("invoke").getString("id")
        send(frame("relay-error", """{"code":"NOT_CONNECTED","dst":"other"}""", secondId))
        send(fromComputer("invoke-result", """{"ok":true,"result":2}""", secondId))
        assertEquals(2, second.await())
        assertTrue(link.isOpen)
    }

    @Test fun aMatchedOfflineRelayErrorEndsTheLink() = session {
        connect()
        val call = async { runCatching { link.invoke("local-db:sessions:get", JSONArray()) } }
        val id = next("invoke").getString("id")
        send(frame("relay-error", """{"code":"REMOTE_DISABLED","dst":"other"}""", id))
        send(frame("relay-error", """{"code":"REMOTE_DISABLED","dst":"computer"}""", "stale"))
        send(frame("relay-error", """{"code":"DEVICE_OFFLINE","dst":"computer"}""", id))
        assertEquals("DEVICE_OFFLINE", (call.await().exceptionOrNull() as LinkError).code)
        assertEquals("DEVICE_OFFLINE", (runCatching { link.monitor() }.exceptionOrNull() as LinkError).code)
    }

    @Test fun disablingRemoteControlEndsTheSelectedLinkEvenWhenTheComputerRemainsOnline() = session {
        connect()
        send(frame("presence-changed", """{"deviceId":"computer","online":true,"remoteControlEnabled":false}"""))
        assertEquals("REMOTE_DISABLED", (runCatching { link.monitor() }.exceptionOrNull() as LinkError).code)
    }

    @Test fun onlyTheSelectedComputerGoingOfflineEndsTheSession() = session {
        connect()
        send(frame("presence-changed", """{"deviceId":"other","online":false}"""))
        send(frame("presence-changed", """{"deviceId":"computer","online":true}"""))
        send(fromComputer("push", """{"channel":"still-online"}"""))
        assertEquals("still-online", link.events.receive().channel)
        send(frame("presence-changed", """{"deviceId":"computer","online":false}"""))
        val failure = runCatching { link.monitor() }.exceptionOrNull()
        assertEquals("DEVICE_OFFLINE", (failure as LinkError).code)
    }

    @Test fun expiredWebSocketSessionRequiresLogin() = session {
        connect()
        assertTrue(remote.close(4401, "expired"))
        assertTrue(runCatching { link.monitor() }.exceptionOrNull() is LoginRequired)
    }

    private fun closeWith(code: Int, reason: String, expected: String) = session {
        connect()
        assertTrue(remote.close(code, reason))
        val failure = runCatching { link.monitor() }.exceptionOrNull()
        assertEquals(expected, (failure as LinkError).code)
        assertTrue(link.events.receiveCatching().isClosed)
    }

    @Test fun registrationRemovalIsTerminal() = closeWith(4410, "removed", "ACCESS_REVOKED")
    @Test fun limitIsDistinguishedFromRemoval() = closeWith(4429, "limit", "RATE_LIMITED")
    @Test fun protocolVersionRejectionIsTerminal() = closeWith(4400, "Protocol Version mismatch", "VERSION_MISMATCH")
    @Test fun otherBadRequestClosesRemainRetriable() = closeWith(4400, "bad request", "NOT_CONNECTED")
}
