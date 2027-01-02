package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.PluginAsset
import dev.armyja.cindylite.tasks.PluginBundle
import dev.armyja.cindylite.tasks.PluginPageSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

private data class FetchCall(
    val path: String,
    val method: String,
    val body: String?,
    val offset: Long?,
    val revision: String?
)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PluginPageBridgeTest {
    private val pageId = "page-123"
    private val pluginId = "plugin-demo"

    private class FakeSession(
        override val pageId: String,
        override val pluginId: String,
        override val surface: String = "panel",
        override val channels: Set<String> = setOf("chat", "events"),
        override val unreadAt: Long? = null,
        override val bundle: PluginBundle = PluginBundle("index.html", mapOf(
            "index.html" to PluginAsset("text/html", "<html></html>".toByteArray())
        ))
    ) : PluginPageSession {
        val polls = mutableListOf<Long>()
        val fetches = mutableListOf<FetchCall>()
        val posts = mutableListOf<Pair<String, Any?>>()
        val answers = mutableListOf<Pair<String, Boolean>>()
        val acks = mutableListOf<String>()
        val seen = mutableListOf<Long>()
        var pollHandler: suspend (Long) -> JSONObject = {
            JSONObject().put("events", JSONArray()).put("confirms", JSONArray())
        }
        var fetchHandler: suspend (String, String, String?, Long?, String?) -> JSONObject = {
                _, _, _, _, _ -> error("unexpected fetch")
        }
        var postHandler: suspend (String, Any?) -> Unit = { _, _ -> }
        var answerHandler: suspend (String, Boolean) -> Unit = { _, _ -> }
        var ackHandler: suspend (String) -> Unit = { }
        var seenHandler: suspend (Long) -> Unit = { }

        override suspend fun fetch(path: String, method: String, body: String?, offset: Long?, revision: String?): JSONObject {
            fetches += FetchCall(path, method, body, offset, revision)
            return fetchHandler(path, method, body, offset, revision)
        }

        override suspend fun post(channel: String, data: Any?) {
            posts += channel to data
            postHandler(channel, data)
        }

        override suspend fun poll(after: Long): JSONObject {
            polls += after
            return pollHandler(after)
        }

        override suspend fun seen(seenAt: Long) {
            seen += seenAt
            seenHandler(seenAt)
        }

        override suspend fun answer(confirmId: String, confirmed: Boolean) {
            answers += confirmId to confirmed
            answerHandler(confirmId, confirmed)
        }

        override suspend fun acknowledgeTask(intentId: String) {
            acks += intentId
            ackHandler(intentId)
        }
    }

    private fun emptyPoll() = JSONObject().put("events", JSONArray()).put("confirms", JSONArray())

    private fun poll(
        events: List<JSONObject> = emptyList(),
        confirms: List<JSONObject> = emptyList(),
        notifications: List<JSONObject> = emptyList(),
        intents: List<JSONObject> = emptyList(),
        directories: List<JSONObject>? = null,
        modelPickers: List<JSONObject>? = null,
        unreadAt: Long? = null
    ): JSONObject {
        val obj = JSONObject().put("events", JSONArray(events)).put("confirms", JSONArray(confirms))
        if (notifications.isNotEmpty()) obj.put("notifications", JSONArray(notifications))
        if (intents.isNotEmpty()) obj.put("intents", JSONArray(intents))
        if (directories != null) obj.put("directories", JSONArray(directories))
        if (modelPickers != null) obj.put("modelPickers", JSONArray(modelPickers))
        if (unreadAt != null) obj.put("unreadAt", unreadAt)
        return obj
    }

    private fun confirm(
        id: String = "confirm-1",
        title: String = "确认操作",
        body: String = "确定执行吗？",
        plugin: String = pluginId,
        expiresAt: Long = 9_000_000_000_000L,
        danger: Boolean = false
    ) = JSONObject().put("id", id).put("pluginId", plugin).put("title", title).put("body", body)
        .put("confirmText", "确认").put("cancelText", "取消").put("danger", danger).put("expiresAt", expiresAt)

    private fun event(sequence: Long, channel: String = "events", data: Any? = "payload") = JSONObject()
        .put("sequence", sequence).put("channel", channel).put("data", data ?: JSONObject.NULL)

    private fun message(type: String, vararg fields: Pair<String, Any?>): String {
        val obj = JSONObject().put("pageId", pageId).put("type", type)
        for ((key, value) in fields) obj.put(key, value ?: JSONObject.NULL)
        return obj.toString()
    }

    private fun messages(sent: List<JSONObject>, type: String) = sent.filter { it.optString("type") == type }

    @Test fun readyAndPortArrivalOrderBothStartExactlyOnePollAfterReady() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 1_000L)
        val sent = mutableListOf<JSONObject>()
        val port = bridge.connect { sent += JSONObject(it) }
        val run = backgroundScope.launch { bridge.runVisible() }
        runCurrent()
        assertTrue(session.polls.isEmpty())
        port.receive(message("ready"))
        runCurrent()
        assertEquals(listOf(0L), session.polls)
        assertTrue(bridge.ready)
        assertTrue(messages(sent, "lifecycle").any { it.optBoolean("active") })
        port.receive(message("ready"))
        runCurrent()
        assertEquals(1, session.polls.size)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(2, session.polls.size)

        // Ready before runVisible also polls exactly once when foreground starts.
        val session2 = FakeSession(pageId, pluginId)
        val bridge2 = PluginPageBridge(session2, PluginDrafts(), { true }, { 0L }, 1_000L)
        val sent2 = mutableListOf<JSONObject>()
        val port2 = bridge2.connect { sent2 += JSONObject(it) }
        port2.receive(message("ready"))
        runCurrent()
        assertTrue(session2.polls.isEmpty())
        val run2 = backgroundScope.launch { bridge2.runVisible() }
        runCurrent()
        assertEquals(listOf(0L), session2.polls)
        assertTrue(bridge2.ready)
        run2.cancelAndJoin()
        run.cancelAndJoin()
    }

    @Test fun eventsAreForwardedOnceAndCursorAdvancesOnlyAfterAcknowledgement() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 1_000L)
        val sent = mutableListOf<JSONObject>()
        val port = bridge.connect { sent += JSONObject(it) }
        session.pollHandler = { emptyPoll() }
        var pollIndex = 0
        session.pollHandler = {
            pollIndex++
            if (pollIndex == 1) poll(
                events = listOf(event(3), event(3), event(2), event(4, data = JSONObject().put("ok", true)))
            ) else poll(events = listOf(event(4)))
        }
        val run = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        val firstEvents = messages(sent, "events")
        assertEquals(1, firstEvents.size)
        assertEquals(listOf(3L, 4L), firstEvents.single().getJSONArray("events").let { array ->
            (0 until array.length()).map { array.getJSONObject(it).getLong("sequence") }
        })
        // Poll cursor is still 0 because JS has not acknowledged.
        assertEquals(listOf(0L), session.polls)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(listOf(0L, 0L), session.polls)
        // Duplicate sequence 4 in the second poll must not be forwarded again.
        assertEquals(1, messages(sent, "events").size)

        port.receive(message("events-ack", "sequence" to 2))
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(2L, session.polls.last())
        port.receive(message("events-ack", "sequence" to 99))
        runCurrent()
        // Acknowledging more than was sent cannot advance past the sent sequence.
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(4L, session.polls.last())
        // Out-of-order and invalid ack values never move the cursor backwards or parse loosely.
        port.receive(message("events-ack", "sequence" to 1))
        port.receive(message("events-ack", "sequence" to "4"))
        port.receive(message("events-ack", "sequence" to 1.5))
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(4L, session.polls.last())
        run.cancelAndJoin()
    }

    @Test fun confirmationComesOnlyFromPollAndRequiresUserAnswerWithMatchingObject() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 1_000L)
        val sent = mutableListOf<JSONObject>()
        val port = bridge.connect { sent += JSONObject(it) }
        var confirm = confirm()
        session.pollHandler = { poll(confirms = listOf(confirm)) }
        val gate = CompletableDeferred<Unit>()
        session.answerHandler = { _, _ -> gate.await() }
        val run = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        val current = requireNotNull(bridge.confirmation)
        assertEquals("confirm-1", current.id)
        assertEquals(0, session.answers.size)

        // JS cannot approve itself; wrong/expired/fabricated requests do nothing.
        port.receive(message("answer", "id" to "confirm-1", "confirmed" to true))
        runCurrent()
        assertEquals(0, session.answers.size)
        bridge.answer(current.copy(title = "伪造"), true)
        assertEquals(0, session.answers.size)
        bridge.answer(current, true)
        assertTrue(bridge.submitting)
        bridge.answer(current, false)
        assertEquals(1, session.answers.size)
        assertEquals("confirm-1" to true, session.answers.single())
        gate.complete(Unit)
        runCurrent()
        assertFalse(bridge.submitting)
        assertNull(bridge.confirmation)

        // The same confirmation id repeated after answer is suppressed.
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(bridge.confirmation)
        run.cancelAndJoin()
    }

    @Test fun wrongIdentityAndExpiredConfirmationsNeverDisplayOrSend() = runTest {
        val session = FakeSession(pageId, pluginId)
        var now = 1_000L
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { now }, 1_000L)
        val port = bridge.connect { }
        val expiredId = "expired-confirm"
        session.pollHandler = {
            poll(confirms = listOf(
                confirm(id = "wrong-plugin", plugin = "other-plugin", expiresAt = now + 10_000),
                confirm(id = expiredId, expiresAt = now - 1),
                confirm(id = "valid", expiresAt = now + 10_000)
            ))
        }
        val run = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        assertEquals("valid", bridge.confirmation?.id)
        // Later poll with the previously expired id cannot resurrect it even if extended.
        session.pollHandler = { poll(confirms = listOf(confirm(id = expiredId, expiresAt = now + 20_000))) }
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(bridge.confirmation)

        // Current confirmation expires: answer is rejected and no session answer occurs.
        session.pollHandler = { poll(confirms = listOf(confirm(id = "short", expiresAt = now + 500))) }
        advanceTimeBy(1_000L)
        runCurrent()
        val short = bridge.confirmation
        assertEquals("short", short?.id)
        now += 600
        bridge.answer(short!!, true)
        assertNull(bridge.confirmation)
        assertEquals(0, session.answers.size)
        // Advancing virtual time to the expiry timer also clears an expired confirmation.
        session.pollHandler = { poll(confirms = listOf(confirm(id = "timer", expiresAt = now + 1_000))) }
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("timer", bridge.confirmation?.id)
        now += 1_000
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(bridge.confirmation)
        run.cancelAndJoin()
    }

    @Test fun cancellationStopsPollingClearsRequestsAndResumeSendsLifecycle() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 1_000L)
        val sent = mutableListOf<JSONObject>()
        val port = bridge.connect { sent += JSONObject(it) }
        session.pollHandler = { poll(confirms = listOf(confirm())) }
        session.fetchHandler = { _, _, _, _, _ -> JSONObject().put("mime", "text/plain").put("status", 200).put("base64", "QQ==") }
        val run = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        assertEquals(1, session.polls.size)
        val original = requireNotNull(bridge.confirmation)
        val pollsBeforeCancel = session.polls.size
        run.cancelAndJoin()
        assertNull(bridge.confirmation)
        assertNull(bridge.destination)
        assertTrue(messages(sent, "lifecycle").any { !it.optBoolean("active") })
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(pollsBeforeCancel, session.polls.size)

        // Old port messages and user actions are rejected while inactive.
        port.receive(message("fetch", "id" to "after-cancel", "path" to "/api", "method" to "GET"))
        runCurrent()
        assertTrue(session.fetches.isEmpty())
        assertEquals(0, messages(sent, "reply").size)

        val resumed = backgroundScope.launch { bridge.runVisible() }
        runCurrent()
        assertTrue(messages(sent, "lifecycle").last().optBoolean("active"))
        assertEquals(pollsBeforeCancel + 1, session.polls.size)
        // Only a new poll may restore an unanswered confirmation. The old UI object is stale.
        val fresh = requireNotNull(bridge.confirmation)
        assertNotSame(original, fresh)
        bridge.answer(original, true)
        assertTrue(session.answers.isEmpty())
        bridge.answer(fresh, false)
        assertEquals(listOf("confirm-1" to false), session.answers)
        port.receive(message("fetch", "id" to "f1", "path" to "/api", "method" to "GET"))
        runCurrent()
        assertEquals(1, session.fetches.size)
        assertEquals(1, messages(sent, "reply").size)
        resumed.cancelAndJoin()
    }

    @Test fun oldPortGenerationAndClosedPortNeverDeliverOrMutateState() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 1_000L)
        val firstSent = mutableListOf<JSONObject>()
        val secondSent = mutableListOf<JSONObject>()
        val first = bridge.connect { firstSent += JSONObject(it) }
        val run = backgroundScope.launch { bridge.runVisible() }
        val second = bridge.connect { secondSent += JSONObject(it) }
        first.receive(message("ready"))
        first.receive(message("fetch", "id" to "old", "path" to "/x", "method" to "GET"))
        runCurrent()
        assertFalse(bridge.ready)
        assertTrue(session.fetchCallsOrPollsEmpty())
        assertTrue(firstSent.isEmpty())
        assertTrue(secondSent.isEmpty())

        second.receive(message("ready"))
        runCurrent()
        second.close()
        runCurrent()
        assertFalse(bridge.ready)
        val before = session.polls.size
        second.receive(message("fetch", "id" to "closed", "path" to "/x", "method" to "GET"))
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(before, session.polls.size)
        assertTrue(session.fetches.isEmpty())
        run.cancelAndJoin()
    }

    private fun FakeSession.fetchCallsOrPollsEmpty(): Boolean = fetches.isEmpty() && polls.isEmpty()

    @Test fun fetchValidatesRestrictedMessagesAndReturnsBoundedResults() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 1_000L)
        val sent = mutableListOf<JSONObject>()
        val port = bridge.connect { sent += JSONObject(it) }
        session.fetchHandler = { _, _, _, _, _ ->
            JSONObject().put("mime", "text/plain").put("base64", "QQ==").put("status", 200)
                .put("nextOffset", 8).put("revision", "rev-1")
        }
        val run = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        port.receive(message("fetch", "id" to "ok", "path" to "/api/items?q=1", "method" to "post",
            "body" to "hello", "offset" to 4, "revision" to "r0"))
        runCurrent()
        assertEquals(1, session.fetches.size)
        val call = session.fetches.single()
        assertEquals("/api/items?q=1", call.path)
        assertEquals("POST", call.method)
        assertEquals("hello", call.body)
        assertEquals(4L, call.offset)
        assertEquals("r0", call.revision)
        val reply = messages(sent, "reply").single { it.optString("id") == "ok" }
        val result = reply.getJSONObject("result")
        assertEquals("text/plain", result.getString("mime"))
        assertEquals("QQ==", result.getString("base64"))
        assertEquals(200L, result.getLong("status"))
        assertEquals(8L, result.getLong("nextOffset"))
        assertEquals("rev-1", result.getString("revision"))

        // Reject network paths, traversal, external URIs, oversized bodies and bad result fields.
        for ((index, badPath) in listOf("https://example.invalid/x", "//example.invalid/x", "/../secret",
            "/a/../b", "/a%2f..%2fb", "/a\\b", "/api#frag", "relative/path").withIndex()) {
            port.receive(message("fetch", "id" to "bad$index", "path" to badPath, "method" to "GET"))
        }
        port.receive(message("fetch", "id" to "big", "path" to "/api", "method" to "POST",
            "body" to "a".repeat(PLUGIN_PAGE_MAX_BODY_BYTES + 1)))
        port.receive(message("fetch", "id" to "x", "path" to "/api", "method" to "TRACE"))
        port.receive(JSONObject().put("pageId", "other").put("type", "fetch").put("id", "wrong")
            .put("path", "/api").put("method", "GET").toString())
        runCurrent()
        assertEquals(1, session.fetches.size)
        for (id in listOf("bad0", "bad1", "bad2", "bad3", "bad4", "bad5", "bad6", "bad7", "big", "x")) {
            assertTrue(messages(sent, "reply").any { it.optString("id") == id && it.optBoolean("error") })
        }
        assertFalse(messages(sent, "reply").any { it.optString("id") == "wrong" })

        session.fetchHandler = { _, _, _, _, _ -> JSONObject().put("mime", "text/plain").put("base64", "not-base64!").put("status", 200) }
        port.receive(message("fetch", "id" to "bad-result", "path" to "/api", "method" to "GET"))
        runCurrent()
        assertTrue(messages(sent, "reply").any { it.optString("id") == "bad-result" && it.optBoolean("error") })
        run.cancelAndJoin()
    }

    @Test fun postDraftNavigationBackAndContentRenderedRespectWhitelistAndActivity() = runTest {
        val session = FakeSession(pageId, pluginId)
        session.pollHandler = { poll(unreadAt = 42L) }
        val drafts = PluginDrafts()
        val bridge = PluginPageBridge(session, drafts, { true }, { 0L }, 1_000L)
        val sent = mutableListOf<JSONObject>()
        val port = bridge.connect { sent += JSONObject(it) }
        val run = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()

        port.receive(message("draft:set", "id" to "d1", "key" to "draft-1", "value" to JSONObject().put("text", "hello")))
        port.receive(message("draft:get", "id" to "d2", "key" to "draft-1"))
        port.receive(message("draft:get", "id" to "d3", "key" to "missing"))
        port.receive(message("draft:set", "id" to "d4", "key" to "bad/key", "value" to "x"))
        port.receive(message("draft:set", "id" to "big", "key" to "draft-big", "value" to "x".repeat(PLUGIN_PAGE_MAX_BODY_BYTES)))
        runCurrent()
        val d2 = messages(sent, "draft:reply").single { it.optString("id") == "d2" }
        assertEquals("hello", d2.getJSONObject("value").getString("text"))
        val d3 = messages(sent, "draft:reply").single { it.optString("id") == "d3" }
        assertTrue(d3.isNull("value"))
        assertTrue(messages(sent, "draft:reply").any { it.optString("id") == "big" && it.optBoolean("error") })
        assertFalse(messages(sent, "draft:reply").any { it.optString("id") == "d4" })

        port.receive(message("post", "channel" to "chat", "data" to JSONObject().put("n", 1)))
        port.receive(message("post", "channel" to "undeclared", "data" to "no"))
        port.receive(message("post", "channel" to "chat", "data" to "x".repeat(PLUGIN_PAGE_MAX_BODY_BYTES + 1)))
        runCurrent()
        assertEquals(1, session.posts.size)
        assertEquals("chat", session.posts.single().first)

        port.receive(message("navigation", "canGoBack" to true, "title" to "  页面标题  "))
        runCurrent()
        assertTrue(bridge.canGoBack)
        assertEquals("页面标题", bridge.title)
        port.receive(message("navigation", "canGoBack" to true, "title" to "bad\u0001title"))
        runCurrent()
        assertEquals("页面标题", bridge.title)
        assertTrue(bridge.back())
        assertTrue(messages(sent, "back").isNotEmpty())
        port.receive(message("navigation", "canGoBack" to false))
        runCurrent()
        assertFalse(bridge.canGoBack)
        assertFalse(bridge.back())

        port.receive(message("content-rendered", "seenAt" to 20000))
        port.receive(message("content-rendered", "seenAt" to 42))
        port.receive(message("content-rendered", "seenAt" to 42))
        port.receive(message("content-rendered", "seenAt" to "bad"))
        runCurrent()
        assertEquals(listOf(42L), session.seen)

        port.receive(message("unknown-type", "x" to 1))
        port.receive(JSONObject().put("pageId", "wrong").put("type", "navigation").put("canGoBack", true).toString())
        runCurrent()
        assertFalse(bridge.canGoBack)
        run.cancelAndJoin()
    }

    @Test fun contentRenderedOnlyAppliesToPanelSurfaceAndResourceErrorFailsPage() = runTest {
        val settings = FakeSession(pageId, pluginId, surface = "settings")
        val bridge = PluginPageBridge(settings, PluginDrafts(), { true }, { 0L }, 1_000L)
        val port = bridge.connect { }
        val run = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        port.receive(message("content-rendered", "seenAt" to 10))
        runCurrent()
        assertTrue(settings.seen.isEmpty())
        port.receive(message("resource-error"))
        runCurrent()
        assertTrue(bridge.failed)
        run.cancelAndJoin()
    }

    @Test fun pollFailuresAreBoundedAndSuccessClearsFailure() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 1_000L)
        val port = bridge.connect { }
        val run = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        assertEquals(1, session.polls.size)

        // One transient failure sets failed but a later success clears it.
        var shouldFail = true
        session.pollHandler = { if (shouldFail) throw IllegalStateException("offline") else emptyPoll() }
        advanceTimeBy(1_000L)
        runCurrent()
        assertFalse(bridge.failed)
        assertEquals(2, session.polls.size)
        advanceTimeBy(1_000L)
        runCurrent()
        assertFalse(bridge.failed)
        assertEquals(3, session.polls.size)
        shouldFail = false
        advanceTimeBy(2_000L)
        runCurrent()
        assertFalse(bridge.failed)
        assertEquals(4, session.polls.size)

        // Permanent failure stops after three consecutive attempts (bounded).
        val before = session.polls.size
        session.pollHandler = { throw IllegalStateException("offline") }
        advanceTimeBy(1_000L)
        runCurrent()
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(before + 3, session.polls.size)
        assertTrue(bridge.failed)
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(before + 3, session.polls.size)
        run.cancelAndJoin()
    }

    @Test fun singlePollInFlightAndNoPollingBeforeReady() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 100L)
        val port = bridge.connect { }
        val gate = CompletableDeferred<Unit>()
        session.pollHandler = { gate.await(); emptyPoll() }
        val run = backgroundScope.launch { bridge.runVisible() }
        advanceTimeBy(1_000L)
        runCurrent()
        assertTrue(session.polls.isEmpty())
        port.receive(message("ready"))
        runCurrent()
        assertEquals(1, session.polls.size)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, session.polls.size)
        gate.complete(Unit)
        runCurrent()
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(2, session.polls.size)
        run.cancelAndJoin()
    }

    @Test fun unsupportedRequestsAreExplicitAndTaskIntentNeedsAckBeforeOpen() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 1_000L)
        val port = bridge.connect { }
        val gate = CompletableDeferred<Unit>()
        session.ackHandler = { gate.await() }
        session.pollHandler = {
            poll(
                directories = listOf(JSONObject().put("id", "dir")),
                modelPickers = listOf(JSONObject().put("requestId", "model")),
                intents = listOf(
                    JSONObject().put("id", "task-intent").put("pluginId", pluginId).put("ghostName", "demo")
                        .put("kind", "task").put("taskId", "task-42"),
                    JSONObject().put("id", "preview-intent").put("pluginId", pluginId).put("ghostName", "demo")
                        .put("kind", "preview").put("url", "https://example.invalid")
                )
            )
        }
        val run = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        assertTrue(bridge.unsupported)
        val destination = bridge.destination
        val task = requireNotNull(destination as? PluginDestination.Task)
        assertEquals("task-42", task.sessionId)
        assertEquals("task-intent", task.intentId)
        assertTrue(session.acks.isEmpty())
        val opened = mutableListOf<PluginDestination>()
        bridge.resolve(task, true) { opened += it }
        assertTrue(bridge.submitting)
        assertEquals(listOf("task-intent"), session.acks)
        assertTrue(opened.isEmpty())
        gate.complete(Unit)
        runCurrent()
        assertFalse(bridge.submitting)
        assertNull(bridge.destination)
        assertEquals(listOf<PluginDestination>(task), opened)
        // No automatic replay on repeated resolve; old target rejected.
        bridge.resolve(task, true) { opened += it }
        assertEquals(1, session.acks.size)
        assertEquals(1, opened.size)
        run.cancelAndJoin()
    }

    @Test fun rejectedTaskIntentStillAcknowledgesButNeverOpensAndAckFailureBlocksOpen() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 1_000L)
        val port = bridge.connect { }
        val intent = JSONObject().put("id", "intent-1").put("pluginId", pluginId).put("ghostName", "demo")
            .put("kind", "task").put("taskId", "task-7")
        session.pollHandler = { poll(intents = listOf(intent)) }
        val run = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        val target = bridge.destination as PluginDestination.Task
        val opened = mutableListOf<PluginDestination>()
        bridge.resolve(target, false) { opened += it }
        runCurrent()
        assertEquals(listOf("intent-1"), session.acks)
        assertTrue(opened.isEmpty())
        assertNull(bridge.destination)

        session.acks.clear()
        session.ackHandler = { throw IllegalStateException("offline") }
        intent.put("id", "intent-2")
        advanceTimeBy(1_000L)
        runCurrent()
        val second = bridge.destination as? PluginDestination.Task
        assertNotNull(second)
        bridge.resolve(second!!, true) { opened += it }
        runCurrent()
        assertTrue(opened.isEmpty())
        assertTrue(bridge.failed)
        assertNull(bridge.destination)
        run.cancelAndJoin()
    }

    @Test fun linkSupportsHttpsAndSameAppTaskAndResolveOnlyCurrentTarget() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 1_000L)
        val sent = mutableListOf<JSONObject>()
        val port = bridge.connect { sent += JSONObject(it) }
        val run = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        port.receive(message("link", "url" to "https://example.invalid/doc?q=1"))
        runCurrent()
        val external = bridge.destination as? PluginDestination.External
        assertEquals("https://example.invalid/doc?q=1", external?.httpsUrl)
        val opened = mutableListOf<PluginDestination>()
        // A stale/fabricated destination object cannot be resolved.
        bridge.resolve(PluginDestination.External("https://example.invalid/doc?q=1"), true) { opened += it }
        assertTrue(opened.isEmpty())
        bridge.resolve(external!!, false) { opened += it }
        assertTrue(opened.isEmpty())
        assertNull(bridge.destination)

        for (bad in listOf("http://example.invalid/x", "javascript:alert(1)", "file:///etc/passwd",
            "cindy://sessions/../other", "cindy://other/x")) {
            port.receive(message("link", "url" to bad))
        }
        runCurrent()
        assertNull(bridge.destination)

        port.receive(message("link", "url" to "cindy://sessions/task-9"))
        runCurrent()
        val task = bridge.destination as? PluginDestination.Task
        assertEquals("task-9", task?.sessionId)
        assertNull(task?.intentId)
        bridge.resolve(task!!, true) { opened += it }
        assertEquals(listOf<PluginDestination>(task), opened)
        run.cancelAndJoin()
    }

    @Test fun loadFailedStopsPollingClearsRequestsAndRejectsOldPortUntilReconnect() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 1_000L)
        val sent = mutableListOf<JSONObject>()
        val port = bridge.connect { sent += JSONObject(it) }
        session.pollHandler = { poll(confirms = listOf(confirm())) }
        val run = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        assertNotNull(bridge.confirmation)
        val before = session.polls.size
        bridge.loadFailed()
        runCurrent()
        assertTrue(bridge.failed)
        assertNull(bridge.confirmation)
        port.receive(message("fetch", "id" to "f", "path" to "/api", "method" to "GET"))
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(before, session.polls.size)
        assertTrue(session.fetches.isEmpty())

        val sent2 = mutableListOf<JSONObject>()
        val newPort = bridge.connect { sent2 += JSONObject(it) }
        runCurrent()
        assertFalse(bridge.failed)
        newPort.receive(message("ready"))
        runCurrent()
        assertEquals(before + 1, session.polls.size)
        run.cancelAndJoin()
    }


    @Test fun notificationsAreDeduplicatedAndClearNoticeOnlyClearsCurrentNotice() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 1_000L)
        val port = bridge.connect { }
        val notice = JSONObject().put("id", "notice-1").put("text", "示例通知")
        session.pollHandler = { poll(notifications = listOf(notice, notice)) }
        val run = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        assertEquals("示例通知", bridge.notice)
        bridge.clearNotice()
        assertNull(bridge.notice)
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(bridge.notice)
        session.pollHandler = { poll(notifications = listOf(
            JSONObject().put("id", "notice-2").put("text", "新通知"),
            JSONObject().put("id", "notice-1").put("text", "旧通知")
        )) }
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("新通知", bridge.notice)
        run.cancelAndJoin()
    }

    @Test fun startBeforePortConnectAndAnswerFailureNeverReplays() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L }, 1_000L)
        session.pollHandler = { poll(confirms = listOf(confirm(id = "answer-fail"))) }
        var answerAttempts = 0
        session.answerHandler = { _, _ -> answerAttempts++; throw IllegalStateException("offline") }
        val run = backgroundScope.launch { bridge.runVisible() }
        runCurrent()
        val sent = mutableListOf<JSONObject>()
        val port = bridge.connect { sent += JSONObject(it) }
        port.receive(message("ready"))
        runCurrent()
        val confirmation = bridge.confirmation
        assertNotNull(confirmation)
        bridge.answer(confirmation!!, true)
        runCurrent()
        assertEquals(1, answerAttempts)
        assertTrue(bridge.failed)
        assertNull(bridge.confirmation)
        assertFalse(bridge.submitting)
        // Polling again returns the same old confirmation id, but it is suppressed.
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(bridge.confirmation)
        assertEquals(1, answerAttempts)
        run.cancelAndJoin()
    }

    @Test fun expiredCurrentPageRejectsConnectAndOperationsWithoutSending() = runTest {
        val session = FakeSession(pageId, pluginId)
        var allowed = false
        val bridge = PluginPageBridge(session, PluginDrafts(), { allowed }, { 0L }, 1_000L)
        val sent = mutableListOf<JSONObject>()
        val port = bridge.connect { sent += JSONObject(it) }
        port.receive(message("ready"))
        assertTrue(sent.isEmpty())
        assertTrue(session.polls.isEmpty())
        bridge.runVisible()
        assertTrue(bridge.failed)
        assertTrue(sent.isEmpty())
    }

    @Test fun pluginDraftsAreBoundedAndRejectInvalidKeysAndOversizedValues() {
        val drafts = PluginDrafts()
        assertFalse(drafts.put("bad/key", "1"))
        assertNull(drafts.get("bad/key"))
        assertTrue(drafts.put("one", "1"))
        assertEquals("1", drafts.get("one"))
        assertFalse(drafts.put("big", "\"" + "x".repeat(PLUGIN_PAGE_MAX_BODY_BYTES) + "\""))
        assertNull(drafts.get("big"))
        for (index in 0 until PLUGIN_PAGE_MAX_DRAFT_ENTRIES + 5) {
            assertTrue(drafts.put("key-$index", "v$index"))
        }
        assertTrue(drafts.size() <= PLUGIN_PAGE_MAX_DRAFT_ENTRIES)
        assertNull(drafts.get("key-0"))
        assertNotNull(drafts.get("key-${PLUGIN_PAGE_MAX_DRAFT_ENTRIES + 4}"))
        drafts.clear()
        assertEquals(0, drafts.size())
    }

    @Test fun restrictedProtocolHelpersRejectUnsafePathsLinksAndResults() {
        assertTrue(pluginFetchPathAllowed("/api/items"))
        assertTrue(pluginFetchPathAllowed("/api/items?limit=10&q=a%20b"))
        assertTrue(pluginFetchPathAllowed("/"))
        assertFalse(pluginFetchPathAllowed("/a b"))
        assertFalse(pluginFetchPathAllowed("/a/%252e%252e/b"))
        assertFalse(pluginFetchPathAllowed("/a/%25252e%25252e/b"))
        assertFalse(pluginFetchPathAllowed("//example.invalid/api"))
        assertFalse(pluginFetchPathAllowed("https://example.invalid/api"))
        assertFalse(pluginFetchPathAllowed("/../secret"))
        assertFalse(pluginFetchPathAllowed("/a/%2e%2e/b"))
        assertFalse(pluginFetchPathAllowed("/a%2fb"))
        assertFalse(pluginFetchPathAllowed("/a\\b"))
        assertFalse(pluginFetchPathAllowed("/a#b"))
        assertEquals("POST", pluginFetchMethodAllowed("post"))
        assertNull(pluginFetchMethodAllowed("TRACE"))
        assertNull(pluginFetchMethodAllowed("DELETE"))

        assertTrue(parsePluginDestination("https://example.invalid/a?b=1") is PluginDestination.External)
        assertNull(parsePluginDestination("http://example.invalid/a"))
        assertNull(parsePluginDestination("https://user:pass@example.invalid/a"))
        assertNull(parsePluginDestination("cindy://sessions/../other"))
        val task = parsePluginDestination("cindy://sessions/task%2D1") as? PluginDestination.Task
        assertEquals("task-1", task?.sessionId)
        assertNull(parsePluginDestination("cindy://sessions/task-1?device=other"))

        val valid = pluginFetchResultJson(JSONObject().put("mime", "text/plain").put("base64", "QQ==").put("status", 200))
        assertNotNull(valid)
        assertNull(pluginFetchResultJson(JSONObject().put("mime", "text/plain").put("base64", "QQ==").put("status", 99)))
        assertNull(pluginFetchResultJson(JSONObject().put("mime", "text/plain").put("base64", "%%%=").put("status", 200)))
        assertNull(pluginFetchResultJson(JSONObject().put("mime", "").put("base64", "").put("status", 200)))
        assertFalse(pluginJsonValueValid("x".repeat(PLUGIN_PAGE_MAX_BODY_BYTES + 1)))
        assertTrue(pluginMessageDepthValid("{\"a\":[1,2]}"))
        assertFalse(pluginMessageDepthValid("{\"a\":" + "[".repeat(PLUGIN_PAGE_MAX_JSON_DEPTH + 1) + "0" + "]".repeat(PLUGIN_PAGE_MAX_JSON_DEPTH + 1) + "}"))
    }

    @Test fun returningFromBackgroundNeverResendsAnUnacknowledgedDecision() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L })
        val wait = CompletableDeferred<Unit>()
        session.answerHandler = { _, _ -> wait.await() }
        session.pollHandler = { poll(confirms = listOf(confirm())) }
        val port = bridge.connect { }
        val initial = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        bridge.answer(requireNotNull(bridge.confirmation), true)
        initial.cancelAndJoin()
        val resumed = backgroundScope.launch { bridge.runVisible() }
        runCurrent()
        assertNull(bridge.confirmation)
        assertEquals(listOf("confirm-1" to true), session.answers)
        resumed.cancelAndJoin()
    }

    @Test fun changedConfirmationCannotBeApprovedFromStalePrompt() = runTest {
        val session = FakeSession(pageId, pluginId)
        val bridge = PluginPageBridge(session, PluginDrafts(), { true }, { 0L })
        session.pollHandler = { poll(confirms = listOf(confirm())) }
        val port = bridge.connect { }
        val initial = backgroundScope.launch { bridge.runVisible() }
        port.receive(message("ready"))
        runCurrent()
        val old = requireNotNull(bridge.confirmation)
        session.pollHandler = { poll(confirms = listOf(confirm(body = "changed", danger = true))) }
        advanceTimeBy(1_000L)
        runCurrent()
        assertNull(bridge.confirmation)
        bridge.answer(old, true)
        assertTrue(session.answers.isEmpty())
        initial.cancelAndJoin()
    }
}
