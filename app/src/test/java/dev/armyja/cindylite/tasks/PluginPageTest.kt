package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import kotlinx.coroutines.CancellationException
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
    private fun result(data: Any) = JSONObject().put("result", data).put("effects", JSONArray())
    private fun asset(bytes: ByteArray, type: String = mime) = JSONObject().put("mime", type)
        .put("base64", Base64.getEncoder().encodeToString(bytes))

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
            if (id == "asset" || id == "close") assertEquals(pageId, input.getString("pageId"))
            else assertEquals(0, input.length())
            action(id, input)
        }
    }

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

    @Test fun onlyApprovedCurrentAndExplicitlyListedSurfaceCanConnect() = runTest {
        val page = remote().pluginPage(pc, plugin)
        val denied = detail().also { it.capabilities().getJSONObject("usage").put("approvalRequired", true) }
        val retired = detail().also { it.capabilities().getJSONObject("usage").put("retired", true) }
        val setup = detail().also { it.capabilities().getJSONObject("usage").getJSONObject("setup").put("state", "required") }
        val duplicate = detail().also { it.getJSONArray("actions").put(JSONObject().put("id", "open:panel")) }
        val version = detail().also { it.getJSONArray("blocks").getJSONObject(1).put("fallbackMarkdown", "2.0") }
        for (stale in listOf(denied, retired, setup, duplicate, version, detail().put("revision", "r2"))) {
            assertTrue(runCatching { remote(stale).pluginDocument(pc, plugin, page, "panel") { true } }
                .exceptionOrNull() is IOException)
        }
        val noCalls = TaskRpc { _, _ -> error("Unexpected RPC") }
        for (item in listOf(plugin.copy(approved = false), plugin.copy(enabled = false),
            plugin.copy(pageRestricted = true), plugin.copy(instanceKey = "demo"))) {
            assertTrue(runCatching { noCalls.pluginDocument(pc, item, page, "panel") { true } }
                .exceptionOrNull() is IOException)
        }
        for (surface in listOf("mainView", "post", "settings:grant", "file:/x", "panel")) {
            assertTrue(runCatching { noCalls.pluginDocument(pc, plugin, page, surface) { surface != "panel" } }
                .exceptionOrNull() is IOException)
        }
    }

    @Test fun loadsOnlyStaticBundleChunksAndClosesImmediatelyWithoutBridge() = runTest {
        val page = remote().pluginPage(pc, plugin)
        val html = ByteArray(chunk + 1) { (it % 253).toByte() }
        val css = "body{}".toByteArray()
        val document = opened(html.size)
        document.getJSONArray("files").put(file("web/main.css", "text/css; charset=utf-8", css.size))
            .put(file("ignore.js", "text/javascript; charset=utf-8", 5))
            .put(file("ignore.json", "application/json; charset=utf-8", 100))
            .put(file("ignore.html", mime, 12)).put(file("ignore.ico", "image/x-icon", 25))
        val calls = mutableListOf<String>()
        val rpc = remote { id, input ->
            calls += id
            when (id) {
                "open:panel" -> result(document)
                "asset" -> {
                    val offset = input.getInt("offset")
                    when (input.getString("path")) {
                        entry -> result(asset(html.copyOfRange(offset, minOf(offset + chunk, html.size))))
                        "web/main.css" -> result(asset(css, "text/css; charset=utf-8"))
                        else -> error("Unexpected resource")
                    }
                }
                "close" -> JSONObject().put("effects", JSONArray())
                else -> error("Unexpected action")
            }
        }
        val loaded = rpc.pluginDocument(pc, plugin, page, "panel") { true }
        assertEquals(entry, loaded.entry)
        assertEquals(setOf(entry, "web/main.css"), loaded.files.keys)
        assertArrayEquals(html, loaded.files.getValue(entry).bytes)
        assertArrayEquals(css, loaded.files.getValue("web/main.css").bytes)
        assertEquals(listOf("open:panel", "asset", "asset", "asset", "close"), calls)
        assertFalse(loaded.toString().contains(entry))
    }

    @Test fun malformedManifestCannotRequestAnyAssetsAndAlwaysReleasesOwnedPage() = runTest {
        val page = remote().pluginPage(pc, plugin)
        fun withFile(path: String, type: String = mime, size: Int = 1) =
            opened().also { it.getJSONArray("files").put(file(path, type, size)) }
        for (document in listOf(opened().put("surface", "settings"), opened().put("entry", "../bad.html"),
            opened(0), opened(2 * 1024 * 1024 + 1), opened().put("channels", JSONArray().put("grant access")),
            withFile(entry), withFile("file:///bad.html"), withFile("web/%2e%2e/bad.html"),
            withFile("web/../bad.html"), withFile("web/CON.html"), withFile("x.png", mime),
            withFile("x.txt", "text/plain", -1), withFile("x.js", "text/javascript", 64 * 1024 * 1024))) {
            val calls = mutableListOf<String>()
            val rpc = remote { id, _ -> calls += id; result(document) }
            assertTrue(runCatching { rpc.pluginDocument(pc, plugin, page, "panel") { true } }
                .exceptionOrNull() is IOException)
            assertEquals(listOf("open:panel", "close"), calls)
        }
    }

    @Test fun neverUsesForeignSessionOrDownloadsAfterLeavingThePage() = runTest {
        val page = remote().pluginPage(pc, plugin)
        for (state in listOf("foreign", "invalid", "left")) {
            val calls = mutableListOf<String>()
            var visible = true
            val rpc = remote { id, _ ->
                calls += id
                when (id) {
                    "open:panel" -> when (state) {
                        "foreign" -> result(opened().put("pluginId", "another"))
                        "invalid" -> result(opened().put("pageId", "unbound"))
                        else -> { visible = false; result(opened()) }
                    }
                    "close" -> JSONObject()
                    else -> error("Unexpected action")
                }
            }
            assertTrue(runCatching { rpc.pluginDocument(pc, plugin, page, "panel") { visible } }
                .exceptionOrNull() is IOException)
            val expected = if (state == "left") listOf("open:panel", "close") else listOf("open:panel")
            assertEquals(expected, calls)
        }
    }

    @Test fun transferRejectsCorruptionAndReleasesSessionAfterCancellationOrLossOfAccess() = runTest {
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
                        else -> { active = false; result(asset(byteArrayOf(1))) }
                    }
                    "close" -> JSONObject()
                    else -> error("Unexpected action")
                }
            }
            val error = runCatching { rpc.pluginDocument(pc, plugin, page, "panel") { active } }.exceptionOrNull()
            assertTrue(if (failure == "cancel") error is CancellationException else error is IOException)
            assertEquals(listOf("open:panel", "asset", "close"), calls)
        }
    }
}
