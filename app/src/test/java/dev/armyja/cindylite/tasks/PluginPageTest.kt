package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.Base64

class PluginPageTest : LocalizedTest() {
    private val pc = Computer("desktop", "Computer", "mac", true, true, false)
    private val plugin = InstalledPlugin("demo", "Demo", "example", true, "1.2", null, null,
        false, true, "_ns__example__demo", pc.id)
    private val get = "maker:remote-resources:get"
    private val invoke = "maker:remote-resources:invoke"
    private val pageId = java.util.UUID(0L, 73L).toString()
    private val mime = "text/html; charset=utf-8"
    private val entry = "web/index.html"
    private val chunk = 48 * 1024

    private fun ref() = JSONObject().put("collectionId", "plugins").put("kind", "plugin")
        .put("id", plugin.instanceKey)
    private fun detail() = JSONObject("""
        {"revision":"r1","display":{"title":"Demo","status":{"label":"enabled"}},
         "actions":[{"id":"open:panel","disabled":false},{"id":"open:mainView","disabled":true},
                    {"id":"open:settings"},{"id":"disable"},{"id":"open:post"}],
         "blocks":[
          {"id":"about","primitive":"markdown","fallbackMarkdown":"Description"},
          {"id":"version","primitive":"status","fallbackMarkdown":"1.2"},
          {"id":"capabilities","primitive":"plugin-capabilities","data":{
            "mobile":true,"readme":true,
            "details":[{"key":"identifier","title":"ID","value":"demo"},
                       {"key":"location","title":"Install","value":"private directory"},
                       {"key":"source","title":"Source","value":"Market"}],
            "permissions":[{"title":"Network","description":"Example host"}],
            "tools":[{"name":"list","description":"List files"},{"name":"status","description":"token=private"}],
            "usage":{"approvalRequired":false,"retired":false,"setup":{"state":"ready"}}
          }}]}
    """).put("ref", ref())

    private fun JSONObject.capabilities() = getJSONArray("blocks").getJSONObject(2).getJSONObject("data")
    private fun file(path: String, mime: String, size: Int) =
        JSONObject().put("path", path).put("mime", mime).put("size", size)
    private fun opened(size: Int = 1) =
        JSONObject().put("pageId", pageId).put("pluginId", plugin.instanceKey).put("title", "Demo")
            .put("entry", entry).put("surface", "panel").put("channels", JSONArray().put("example:init"))
            .put("files", JSONArray().put(file(entry, mime, size)))
    private fun result(data: Any?) = JSONObject().put("result", data ?: JSONObject.NULL)
        .put("effects", JSONArray())
    private fun receipt() = JSONObject().put("effects", JSONArray())
    private fun asset(bytes: ByteArray, type: String = mime) = JSONObject().put("mime", type)
        .put("base64", Base64.getEncoder().encodeToString(bytes))
    private fun fetchResult(
        status: Int = 200,
        type: String = "application/octet-stream",
        bytes: ByteArray = byteArrayOf(),
        nextOffset: Long? = null,
        revision: String? = null
    ) = JSONObject().put("status", status).put("mime", type)
        .put("base64", Base64.getEncoder().encodeToString(bytes))
        .apply {
            if (nextOffset != null) put("nextOffset", nextOffset)
            if (revision != null) put("revision", revision)
        }
    private fun confirm(id: String = "confirm-1") = JSONObject().put("id", id)
        .put("pluginId", plugin.instanceKey).put("title", "Allow").put("body", "Proceed")
        .put("confirmText", "Yes").put("cancelText", JSONObject.NULL)
        .put("danger", true).put("expiresAt", 123456789L)
    private fun taskIntent(id: String = "intent-1") = JSONObject().put("id", id)
        .put("pluginId", plugin.instanceKey).put("ghostName", "Demo")
        .put("kind", "task").put("taskId", "task-1")
    private fun pollValue() = JSONObject()
        .put("events", JSONArray()
            .put(JSONObject().put("sequence", 1).put("channel", "example:init")
                .put("data", JSONObject().put("saved", true)))
            .put(JSONObject().put("sequence", 2).put("channel", "example:init")
                .put("data", JSONArray().put("x"))))
        .put("confirms", JSONArray().put(confirm()))
        .put("notifications", JSONArray().put(JSONObject().put("id", "notice-1").put("text", "Saved")))
        .put("unreadAt", 43L)
        .put("directories", JSONArray())
        .put("modelPickers", JSONArray())
        .put("intents", JSONArray().put(taskIntent()))

    private fun remote(
        resource: JSONObject = detail(),
        action: (String, JSONObject) -> JSONObject = { _, _ -> error("Unexpected plugin action") }
    ) = TaskRpc { channel, args ->
        assertEquals(1, args.length())
        val packet = args.getJSONObject(0)
        val client = packet.getJSONObject("client")
        assertEquals(1, client.getInt("protocolVersion"))
        assertEquals("zh-CN", client.getString("locale"))
        val target = packet.getJSONObject(if (channel == get) "ref" else "resourceRef")
        assertEquals("plugins", target.getString("collectionId"))
        assertEquals("plugin", target.getString("kind"))
        assertEquals(plugin.instanceKey, target.getString("id"))
        if (channel == get) {
            assertTrue(client.getJSONArray("primitives").toString().contains("plugin-capabilities"))
            resource
        } else {
            assertEquals(invoke, channel)
            assertEquals("plugins", packet.getString("collectionId"))
            val id = packet.getString("actionId")
            assertEquals(if (id == "readme:get") "[]" else """["plugin-page"]""",
                client.getJSONArray("primitives").toString())
            val input = packet.getJSONObject("input")
            action(id, input)
        }
    }

    private suspend fun assertIo(block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue("expected IOException but got $error", error is IOException)
    }

    private fun mimeFor(path: String) = pluginMimeTypes.getValue(path.substringAfterLast('.').lowercase())

    @Test fun nativeDetailUsesInstanceKeyOmitsPrivateDataAndNeverLaunchesPlugin() = runTest {
        val page = remote().pluginPage(pc, plugin)
        assertEquals("1.2", page.version)
        assertEquals("Description", page.description)
        assertEquals(listOf("panel", "settings"), page.surfaces)
        assertEquals(listOf("demo", "Market"), page.details.map { it.description })
        assertEquals("Example host", page.permissions.single().description)
        assertEquals(listOf("list", "status"), page.tools.map { it.title })
        assertEquals("", page.tools.last().description)
        assertFalse(page.toString().contains("Market"))
        assertTrue(page.readme)
    }

    @Test fun rejectsStaleOrSharedDevicesAndMisdirectedResponses() = runTest {
        val noCalls = TaskRpc { _, _ -> error("Unexpected RPC") }
        for (computer in listOf(pc.copy(id = "other"), pc.copy(online = false),
            pc.copy(id = "share:demo"), pc.copy(platform = "android"), pc.copy(enabled = false))) {
            assertTrue(runCatching { noCalls.pluginPage(computer, plugin) }.exceptionOrNull() is IOException)
            assertTrue(runCatching { noCalls.pluginReadme(computer, plugin) }.exceptionOrNull() is IOException)
        }
        for (bad in listOf(detail().put("ref", ref().put("id", "demo")),
            detail().put("ref", ref().put("kind", "room")), detail().put("revision", ""),
            detail().put("ok", false), detail().put("blocks", JSONArray()))) {
            assertTrue(runCatching { remote(bad).pluginPage(pc, plugin) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun readmeIsLocalizedStrictlyBoundedAndContainsNoImagePayload() = runTest {
        fun manual() = JSONObject().put("path", "docs/README.md").put("markdown", "# Demo")
            .put("images", JSONObject().put("ignore", "https://example.invalid"))
        fun reader(answer: JSONObject) = remote { id, _ ->
            assertEquals("readme:get", id)
            answer
        }
        assertEquals("# Demo", reader(result(manual())).pluginReadme(pc, plugin))
        assertNull(reader(result(JSONObject.NULL)).pluginReadme(pc, plugin))
        for (bad in listOf(result(manual().put("path", "../README.md")),
            result(manual().put("markdown", "字".repeat(45000))), result(manual().put("images", JSONArray())),
            result(manual()).put("resourceRef", ref().put("id", "other")), result(manual()).put("actionId", "post"),
            result(manual()).put("effects", JSONArray().put(JSONObject())), JSONObject())) {
            assertTrue(runCatching { reader(bad).pluginReadme(pc, plugin) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun onlyApprovedCurrentVersionedAndExplicitlyListedSurfaceCanConnect() = runTest {
        val page = remote().pluginPage(pc, plugin)
        val denied = detail().also { it.capabilities().getJSONObject("usage").put("approvalRequired", true) }
        val retired = detail().also { it.capabilities().getJSONObject("usage").put("retired", true) }
        val setup = detail().also { it.capabilities().getJSONObject("usage").getJSONObject("setup").put("state", "required") }
        val duplicate = detail().also { it.getJSONArray("actions").put(JSONObject().put("id", "open:panel")) }
        val version = detail().also { it.getJSONArray("blocks").getJSONObject(1).put("fallbackMarkdown", "2.0") }
        for (stale in listOf(denied, retired, setup, duplicate, version, detail().put("revision", "r2"))) {
            assertIo { remote(stale).withPluginPage(pc, plugin, page, "panel", { true }) {} }
        }
        val noCalls = TaskRpc { _, _ -> error("Unexpected RPC") }
        for (item in listOf(plugin.copy(approved = false), plugin.copy(enabled = false),
            plugin.copy(pageRestricted = true), plugin.copy(instanceKey = "demo"))) {
            assertIo { noCalls.withPluginPage(pc, item, page, "panel", { true }) {} }
        }
        val wrongVersion = page.copy(version = "9.9")
        assertIo { noCalls.withPluginPage(pc, plugin, wrongVersion, "panel", { true }) {} }
        val wrongComputer = page.copy(computerId = "other")
        assertIo { noCalls.withPluginPage(pc, plugin, wrongComputer, "panel", { true }) {} }
        for (surface in listOf("mainView", "post", "settings:grant", "file:/x", "")) {
            assertIo { noCalls.withPluginPage(pc, plugin, page, surface, { surface != "panel" }) {} }
        }
        val settingsPage = page.copy(surfaces = listOf("panel", "settings"))
        val withoutSettings = detail().also { it.getJSONArray("actions").remove(2) }
        assertIo { remote(withoutSettings).withPluginPage(pc, plugin, settingsPage, "settings", { true }) {} }
    }

    @Test fun loadsBundleIncludingScriptsAndJsonAndKeepsSessionAliveDuringUse() = runTest {
        val page = remote().pluginPage(pc, plugin)
        val html = ByteArray(chunk + 1) { (it % 253).toByte() }
        val css = "body{}".toByteArray()
        val js = "export const value = 1;".toByteArray()
        val mjs = "export * from './app.js';".toByteArray()
        val json = """{"ok":true}""".toByteArray()
        val bytes = mapOf(
            entry to html,
            "web/main.css" to css,
            "web/app.js" to js,
            "web/app.mjs" to mjs,
            "web/data.json" to json
        )
        val types = bytes.keys.associateWith { if (it == entry) mime else mimeFor(it) }
        val document = opened(html.size)
        val files = document.getJSONArray("files")
        for ((path, data) in bytes) {
            if (path != entry) files.put(file(path, types.getValue(path), data.size))
        }
        val calls = mutableListOf<String>()
        val rpc = remote { id, input ->
            calls += id
            when (id) {
                "open:panel" -> {
                    assertEquals(true, input.getBoolean("modelPickerRemoteSources"))
                    assertEquals(1, input.length())
                    result(document)
                }
                "asset" -> {
                    assertEquals(pageId, input.getString("pageId"))
                    val path = input.getString("path")
                    val source = bytes.getValue(path)
                    val offset = input.getInt("offset")
                    val part = source.copyOfRange(offset, minOf(offset + chunk, source.size))
                    result(asset(part, types.getValue(path)))
                }
                "close" -> receipt()
                else -> error("Unexpected action $id")
            }
        }
        rpc.withPluginPage(pc, plugin, page, "panel", { true }) { session ->
            assertEquals(pageId, session.pageId)
            assertEquals(plugin.instanceKey, session.pluginId)
            assertEquals("panel", session.surface)
            assertEquals(setOf("example:init"), session.channels)
            assertNull(session.unreadAt)
            assertEquals(entry, session.bundle.entry)
            assertEquals(bytes.keys, session.bundle.files.keys)
            for ((path, data) in bytes) assertArrayEquals(data, session.bundle.files.getValue(path).bytes)
            assertFalse(session.toString().contains(pageId))
            assertFalse(calls.contains("close"))
        }
        assertEquals(1, calls.count { it == "open:panel" })
        assertEquals(1, calls.count { it == "close" })
        assertEquals("close", calls.last())
    }

    @Test fun sessionImplementsOfficialFetchPostPollAnswerSeenAndIntentAckOnceEach() = runTest {
        val page = remote().pluginPage(pc, plugin)
        val calls = mutableListOf<String>()
        val rpc = remote { id, input ->
            calls += id
            if (id != "open:panel") assertEquals(pageId, input.getString("pageId"))
            when (id) {
                "open:panel" -> result(opened())
                "asset" -> result(asset(byteArrayOf(1), mime))
                "fetch" -> if (input.getString("method") == "POST") {
                    assertEquals("/kv", input.getString("path"))
                    assertEquals("{}", input.getString("body"))
                    assertFalse(input.has("offset"))
                    assertFalse(input.has("revision"))
                    result(fetchResult(204, "application/json", byteArrayOf()))
                } else {
                    assertEquals("/library/item.bin?download=1", input.getString("path"))
                    assertEquals("GET", input.getString("method"))
                    assertEquals(0L, input.getLong("offset"))
                    assertEquals("rev-1", input.getString("revision"))
                    assertFalse(input.has("body"))
                    result(fetchResult(200, "application/octet-stream", "abc".toByteArray(), 3L, "rev-1"))
                }
                "post" -> {
                    assertEquals("example:init", input.getString("channel"))
                    assertEquals(true, input.getJSONObject("data").getBoolean("save"))
                    receipt()
                }
                "poll" -> {
                    assertEquals(12L, input.getLong("after"))
                    result(pollValue())
                }
                "seen" -> {
                    assertEquals(42L, input.getLong("seenAt"))
                    result(JSONObject.NULL)
                }
                "answer" -> {
                    assertEquals("confirm-1", input.getString("confirmId"))
                    assertEquals(true, input.getBoolean("confirmed"))
                    result(JSONObject())
                }
                "intent:ack" -> {
                    assertEquals("intent-1", input.getString("intentId"))
                    receipt()
                }
                "close" -> receipt()
                else -> error("Unexpected action $id")
            }
        }
        var retained: PluginPageSession? = null
        rpc.withPluginPage(pc, plugin, page, "panel", { true }) { session ->
            retained = session
            val first = session.fetch("/library/item.bin?download=1", "GET", null, 0L, "rev-1")
            assertEquals(200, first.getInt("status"))
            assertEquals("application/octet-stream", first.getString("mime"))
            assertEquals("abc", String(Base64.getDecoder().decode(first.getString("base64"))))
            assertEquals(3L, first.getLong("nextOffset"))
            assertEquals("rev-1", first.getString("revision"))
            val second = session.fetch("/kv", "POST", "{}", null, null)
            assertEquals(204, second.getInt("status"))
            assertEquals("", second.getString("base64"))
            assertFalse(second.has("nextOffset"))
            session.post("example:init", JSONObject().put("save", true))
            val poll = session.poll(12)
            assertEquals(2, poll.getJSONArray("events").length())
            assertEquals("example:init", poll.getJSONArray("events").getJSONObject(0).getString("channel"))
            assertEquals("confirm-1", poll.getJSONArray("confirms").getJSONObject(0).getString("id"))
            assertEquals(43L, poll.getLong("unreadAt"))
            assertEquals("Saved", poll.getJSONArray("notifications").getJSONObject(0).getString("text"))
            assertEquals("intent-1", poll.getJSONArray("intents").getJSONObject(0).getString("id"))
            session.seen(42)
            session.answer("confirm-1", true)
            session.acknowledgeTask("intent-1")
        }
        assertEquals(mapOf("open:panel" to 1, "asset" to 1, "fetch" to 2, "post" to 1,
            "poll" to 1, "seen" to 1, "answer" to 1, "intent:ack" to 1, "close" to 1),
            calls.groupingBy { it }.eachCount())
        val old = calls.size
        assertIo { retained!!.post("example:init", JSONObject()) }
        assertIo { retained!!.fetch("/kv", "GET", null, null, null) }
        assertEquals(old, calls.size)
    }

    @Test fun malformedOpenCannotRequestAssetsAndClosesOnlyValidatedPage() = runTest {
        val page = remote().pluginPage(pc, plugin)
        fun withFile(path: String, type: String = mime, size: Int = 1) =
            opened().also { it.getJSONArray("files").put(file(path, type, size)) }
        val cases = listOf(
            opened().put("surface", "settings"),
            opened().put("title", ""),
            opened().put("entry", "../bad.html"),
            opened().put("entry", "other.html"),
            opened(0),
            opened(2 * 1024 * 1024 + 1),
            opened().put("channels", JSONArray().put("grant access")),
            opened().put("channels", JSONArray().put("example:init").put("example:init")),
            opened().put("files", JSONArray()),
            withFile(entry),
            withFile("file:///bad.html"),
            withFile("web/%2e%2e/bad.html"),
            withFile("web/../bad.html"),
            withFile("web/CON.html"),
            withFile("x.exe", "application/octet-stream"),
            withFile("x.png", mime),
            withFile("x.txt", "text/plain", -1),
            withFile("x.js", "text/javascript", 64 * 1024 * 1024),
            opened().put("unreadAt", "later")
        )
        for (document in cases) {
            val calls = mutableListOf<String>()
            val rpc = remote { id, _ ->
                calls += id
                when (id) {
                    "open:panel" -> result(document)
                    "close" -> receipt()
                    else -> error("Unexpected action $id")
                }
            }
            assertIo { rpc.withPluginPage(pc, plugin, page, "panel", { true }) { error("use must not run") } }
            assertEquals(listOf("open:panel", "close"), calls)
        }
    }

    @Test fun neverUsesForeignSessionOrKeepsWorkingAfterLeavingThePage() = runTest {
        val page = remote().pluginPage(pc, plugin)
        for (state in listOf("invalid", "foreign")) {
            val calls = mutableListOf<String>()
            val rpc = remote { id, _ ->
                calls += id
                when (id) {
                    "open:panel" -> result(
                        if (state == "foreign") opened().put("pluginId", "another") else opened().put("pageId", "unbound")
                    )
                    "close" -> receipt()
                    else -> error("Unexpected action $id")
                }
            }
            assertIo { rpc.withPluginPage(pc, plugin, page, "panel", { true }) { error("use must not run") } }
            assertEquals(listOf("open:panel"), calls)
        }
        val calls = mutableListOf<String>()
        var active = true
        val rpc = remote { id, _ ->
            calls += id
            when (id) {
                "open:panel" -> {
                    active = false
                    result(opened())
                }
                "close" -> receipt()
                else -> error("Unexpected action $id")
            }
        }
        assertIo { rpc.withPluginPage(pc, plugin, page, "panel", { active }) { error("use must not run") } }
        assertEquals(listOf("open:panel", "close"), calls)
        val none = TaskRpc { _, _ -> error("Unexpected RPC") }
        assertIo { none.withPluginPage(pc, plugin, page, "panel", { false }) { error("use must not run") } }
    }

    @Test fun assetTransferRejectsCorruptionAndClosesOnceOnCancellationOrRevocation() = runTest {
        val page = remote().pluginPage(pc, plugin)
        for (failure in listOf("size", "mime", "encoding", "cancel", "revoked")) {
            val calls = mutableListOf<String>()
            var active = true
            val rpc = remote { id, _ ->
                calls += id
                when (id) {
                    "open:panel" -> result(opened())
                    "asset" -> when (failure) {
                        "size" -> result(asset(byteArrayOf(1, 2)))
                        "mime" -> result(asset(byteArrayOf(1), "image/png"))
                        "encoding" -> result(asset(byteArrayOf(1)).put("base64", "!!!!"))
                        "cancel" -> throw CancellationException()
                        else -> {
                            active = false
                            result(asset(byteArrayOf(1)))
                        }
                    }
                    "close" -> receipt()
                    else -> error("Unexpected action $id")
                }
            }
            val error = runCatching {
                rpc.withPluginPage(pc, plugin, page, "panel", { active }) { error("use must not run") }
            }.exceptionOrNull()
            assertTrue("unexpected $error", if (failure == "cancel") error is CancellationException else error is IOException)
            assertEquals(listOf("open:panel", "asset", "close"), calls)
        }
    }

    @Test fun cancellationWhileOpeningStillCollectsValidatedPageAndClosesOnce() = runTest {
        val page = remote().pluginPage(pc, plugin)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<JSONObject>()
        val calls = mutableListOf<String>()
        val rpc = TaskRpc { channel, args ->
            val packet = args.getJSONObject(0)
            if (channel == get) {
                assertEquals("_ns__example__demo", packet.getJSONObject("ref").getString("id"))
                detail()
            } else {
                assertEquals(invoke, channel)
                val id = packet.getString("actionId")
                calls += id
                when (id) {
                    "open:panel" -> {
                        entered.complete(Unit)
                        release.await()
                    }
                    "close" -> receipt()
                    else -> error("Unexpected action $id")
                }
            }
        }
        val job = launch {
            runCatching { rpc.withPluginPage(pc, plugin, page, "panel", { true }) { error("use must not run") } }
        }
        entered.await()
        job.cancel()
        release.complete(result(opened()))
        job.cancelAndJoin()
        assertEquals(listOf("open:panel", "close"), calls)
    }

    @Test fun cancellationInsideUseAndCloseFailureStillCleanUpExactlyOnce() = runTest {
        val page = remote().pluginPage(pc, plugin)
        val calls = mutableListOf<String>()
        val rpc = remote { id, _ ->
            calls += id
            when (id) {
                "open:panel" -> result(opened())
                "asset" -> result(asset(byteArrayOf(1), mime))
                "close" -> throw IOException("close failed")
                else -> error("Unexpected action $id")
            }
        }
        rpc.withPluginPage(pc, plugin, page, "panel", { true }) { }
        val error = runCatching {
            rpc.withPluginPage(pc, plugin, page, "panel", { true }) { throw CancellationException() }
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals(listOf("open:panel", "asset", "close", "open:panel", "asset", "close"), calls)
    }

    @Test fun operationReceiptsAcceptMissingNullOrEmptyButNotUnexpectedPayloads() = runTest {
        val page = remote().pluginPage(pc, plugin)
        val accepted = listOf(
            receipt(),
            receipt().put("result", JSONObject.NULL),
            receipt().put("result", JSONObject()),
            receipt().put("result", JSONArray()),
            receipt().put("result", "")
        )
        for (reply in accepted) {
            val calls = mutableListOf<String>()
            val rpc = remote { id, _ ->
                calls += id
                when (id) {
                    "open:panel" -> result(opened())
                    "asset" -> result(asset(byteArrayOf(1), mime))
                    "post", "fetch", "poll", "seen", "answer", "intent:ack", "close" -> reply
                    else -> error("Unexpected action $id")
                }
            }
            rpc.withPluginPage(pc, plugin, page, "panel", { true }) { session ->
                session.post("example:init", JSONObject().put("ok", true))
                session.seen(1)
                session.answer("confirm-1", false)
                session.acknowledgeTask("intent-1")
            }
            assertEquals(1, calls.count { it == "close" })
        }
        for (bad in listOf(
            receipt().put("result", JSONObject().put("unexpected", true)),
            receipt().put("result", JSONArray().put(1)),
            receipt().put("result", "not empty"),
            receipt().put("result", true)
        )) {
            val calls = mutableListOf<String>()
            val rpc = remote { id, _ ->
                calls += id
                when (id) {
                    "open:panel" -> result(opened())
                    "asset" -> result(asset(byteArrayOf(1), mime))
                    "seen", "close" -> bad
                    else -> error("Unexpected action $id")
                }
            }
            assertIo { rpc.withPluginPage(pc, plugin, page, "panel", { true }) { it.seen(1) } }
            assertEquals(listOf("open:panel", "asset", "seen", "close"), calls)
        }
    }

    @Test fun readsRequireStructuredResultsAndPollIdentity() = runTest {
        val page = remote().pluginPage(pc, plugin)
        val badFetch = listOf(
            JSONObject().put("effects", JSONArray()),
            result(JSONObject.NULL),
            result(JSONObject()),
            result(fetchResult(200, "application/octet-stream", "abc".toByteArray(), 5L, "r1")),
            result(fetchResult(199, "application/octet-stream", byteArrayOf())),
            result(fetchResult(200, "text/plain").put("base64", "!!!!")),
            result(fetchResult(200, "not mime", byteArrayOf())),
            result(fetchResult(200, "text/plain", byteArrayOf()).put("nextOffset", -1))
        )
        for (reply in badFetch) {
            val calls = mutableListOf<String>()
            val rpc = remote { id, _ ->
                calls += id
                when (id) {
                    "open:panel" -> result(opened())
                    "asset" -> result(asset(byteArrayOf(1), mime))
                    "fetch", "close" -> reply
                    else -> error("Unexpected action $id")
                }
            }
            assertIo {
                rpc.withPluginPage(pc, plugin, page, "panel", { true }) {
                    it.fetch("/kv", "GET", null, null, null)
                }
            }
            assertEquals(listOf("open:panel", "asset", "fetch", "close"), calls)
        }
        val badPolls = listOf(
            JSONObject().put("effects", JSONArray()),
            result(JSONObject.NULL),
            result(JSONObject()),
            result(pollValue().put("events", JSONObject())),
            result(pollValue().put("events", JSONArray().put(JSONObject().put("sequence", 1)
                .put("channel", "foreign").put("data", JSONObject())))),
            result(pollValue().put("events", JSONArray().put(JSONObject().put("sequence", 0)
                .put("channel", "example:init").put("data", JSONObject())))),
            result(pollValue().put("events", JSONArray().put(JSONObject().put("sequence", 1)
                .put("channel", "example:init").put("data", "x".repeat(48 * 1024 + 1))))),
            result(pollValue().put("confirms", JSONArray().put(confirm().put("pluginId", "other")))),
            result(pollValue().put("confirms", JSONArray().put(confirm().put("expiresAt", 0)))),
            result(pollValue().put("unreadAt", "later")),
            result(pollValue().put("unreadAt", java.math.BigInteger.ONE.shiftLeft(64).add(java.math.BigInteger.ONE))),
            result(pollValue().put("unreadAt", java.math.BigInteger.ONE.shiftLeft(53))),
            result(pollValue().put("notifications", JSONArray().put(JSONObject().put("id", "n").put("text", "")))),
            result(pollValue().put("intents", JSONArray().put(taskIntent().put("pluginId", "other")))),
            result(pollValue().put("intents", JSONArray().put(taskIntent().put("kind", "unknown"))))
        )
        for (reply in badPolls) {
            val calls = mutableListOf<String>()
            val rpc = remote { id, _ ->
                calls += id
                when (id) {
                    "open:panel" -> result(opened())
                    "asset" -> result(asset(byteArrayOf(1), mime))
                    "poll", "close" -> reply
                    else -> error("Unexpected action $id")
                }
            }
            assertIo {
                rpc.withPluginPage(pc, plugin, page, "panel", { true }) { it.poll(0) }
            }
            assertEquals(listOf("open:panel", "asset", "poll", "close"), calls)
        }
    }

    @Test fun fetchInputIsPinnedToSafeAbsolutePagePathAndBounds() = runTest {
        val page = remote().pluginPage(pc, plugin)
        val calls = mutableListOf<String>()
        val rpc = remote { id, input ->
            calls += id
            when (id) {
                "open:panel" -> result(opened())
                "asset" -> result(asset(byteArrayOf(1), mime))
                "fetch" -> {
                    assertEquals(pageId, input.getString("pageId"))
                    assertEquals("/kv?x=1", input.getString("path"))
                    assertEquals("GET", input.getString("method"))
                    result(fetchResult(200, "application/json", "[]".toByteArray()))
                }
                "close" -> receipt()
                else -> error("Unexpected action $id")
            }
        }
        rpc.withPluginPage(pc, plugin, page, "panel", { true }) { session ->
            val before = calls.size
            for (path in listOf(
                "https://example.invalid/kv", "//example.invalid/kv", "kv", "/a/../kv",
                "/%2e%2e/kv", "/a%5c..%5cb", "/kv#frag", "/kv\\x", "/a//b",
                "/kv/%zz", "/kv?x=%ZZ", "/" + "a".repeat(2049)
            )) {
                assertIo { session.fetch(path, "GET", null, null, null) }
            }
            val badFetches: List<suspend (PluginPageSession) -> Unit> = listOf(
                { it.fetch("/kv", "get", null, null, null) },
                { it.fetch("/kv", "DELETE", null, null, null) },
                { it.fetch("/other", "POST", "{}", null, null) },
                { it.fetch("/other", "GET", null, 0L, null) },
                { it.fetch("/library/item.bin", "GET", null, 1L, null) },
                { it.fetch("/kv", "GET", "{}".repeat(20000), null, null) },
                { it.fetch("/kv", "GET", null, -1L, null) },
                { it.fetch("/kv", "GET", null, null, "r".repeat(129)) }
            )
            for (call in badFetches) assertIo { call(session) }
            assertIo { session.post("undeclared", JSONObject()) }
            assertIo { session.post("example:init", JSONObject().put("big", "x".repeat(49 * 1024))) }
            assertIo { session.post("example:init", Any()) }
            assertIo { session.seen(-1) }
            assertIo { session.poll(-1) }
            assertIo { session.answer("bad id", true) }
            assertIo { session.acknowledgeTask("bad\nid") }
            assertEquals(before, calls.size)
            val ok = session.fetch("/kv?x=1", "GET", null, null, null)
            assertEquals(200, ok.getInt("status"))
        }
        assertEquals(listOf("open:panel", "asset", "fetch", "close"), calls)
    }

    @Test fun sessionRejectsStaleCallsAndDoesNotRetryFailedWrites() = runTest {
        val page = remote().pluginPage(pc, plugin)
        var active = true
        var postCalls = 0
        val calls = mutableListOf<String>()
        val rpc = remote { id, _ ->
            calls += id
            when (id) {
                "open:panel" -> result(opened())
                "asset" -> result(asset(byteArrayOf(1), mime))
                "post" -> {
                    postCalls += 1
                    throw IOException("write failed")
                }
                "close" -> receipt()
                else -> error("Unexpected action $id")
            }
        }
        var session: PluginPageSession? = null
        assertIo {
            rpc.withPluginPage(pc, plugin, page, "panel", { active }) {
                session = it
                it.post("example:init", JSONObject().put("save", true))
            }
        }
        assertEquals(1, postCalls)
        assertEquals(listOf("open:panel", "asset", "post", "close"), calls)
        val before = calls.size
        assertIo { session!!.post("example:init", JSONObject()) }
        assertEquals(before, calls.size)

        var secondSession: PluginPageSession? = null
        rpc.withPluginPage(pc, plugin, page, "panel", { active }) {
            secondSession = it
            active = false
            assertIo { it.fetch("/kv", "GET", null, null, null) }
            assertIo { it.post("example:init", JSONObject()) }
        }
        assertEquals(listOf("open:panel", "asset", "close"), calls.drop(4))
        assertIo { secondSession!!.seen(1) }
    }
}
