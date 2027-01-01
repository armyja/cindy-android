package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class InstalledPluginsTest : LocalizedTest() {
    private val pc = Computer("pc", "Computer", "mac", true, true, false)
    private val manifest = "maker:remote-resources:manifest"
    private val invoke = "maker:remote-resources:invoke"

    private fun capability(action: JSONObject = JSONObject().put("id", "management:snapshot")) =
        JSONObject().put("protocolVersion", 1).put("collections", JSONArray().put(
            JSONObject().put("id", "plugins").put("actions", JSONArray().put(action))
        ))

    private fun plugin(key: String = "_root__demo", enabled: Boolean = true) = JSONObject()
        .put("instanceKey", key).put("enabled", enabled).put("builtin", true)
        .put("manifest", JSONObject().put("schemaVersion", 3).put("id", "demo")
            .put("name", "Demo").put("version", "1.2.0").put("description", "A description")
            .put("author", "Author").put("settings", JSONObject().put("value", "private")))
        .put("approval", JSONObject().put("state", "approved").put("revision", "12345678-1234-4123-8123-123456789abc"))
        .put("iconDataUrl", "https://example.org/private")

    private fun reply(vararg rows: JSONObject) = JSONObject().put("effects", JSONArray())
        .put("result", JSONObject().put("version", 1).put("ghosts", JSONArray(rows.toList()))
            .put("market", JSONObject().put("items", JSONArray().put(plugin("market-only")))))

    @Test fun usesOnlyAuthorizedSnapshotAndDisplaysBothEnabledAndDisabledInstances() = runTest {
        val channels = mutableListOf<String>()
        val remote = TaskRpc { channel, args ->
            channels.add(channel)
            assertEquals(1, args.length())
            val request = args.getJSONObject(0)
            val client = request.getJSONObject("client")
            assertEquals(1, client.getInt("protocolVersion"))
            assertEquals("""["status","markdown","action","form","list"]""", client.getJSONArray("primitives").toString())
            when (channel) {
                manifest -> {
                    assertEquals(1, request.length())
                    capability()
                }
                invoke -> {
                    assertEquals(4, request.length())
                    assertEquals("plugins", request.getString("collectionId"))
                    assertEquals("management:snapshot", request.getString("actionId"))
                    val input = request.getJSONObject("input")
                    assertEquals(1, input.length())
                    assertEquals("installed", input.getString("read"))
                    reply(plugin("ns__demo", false).put("namespace", "ns")
                        .put("approval", JSONObject().put("state", "legacy-unapproved")), plugin())
                }
                else -> error("Unexpected channel")
            }
        }
        val result = remote.installedPlugins(pc)
        assertEquals(listOf(manifest, invoke), channels)
        assertEquals(2, result.size)
        assertEquals(InstalledPlugin("demo", "Demo", null, true, "1.2.0", "Author",
            "A description", true, true, "_root__demo", "pc"), result.first())
        assertFalse(result.last().enabled)
        assertFalse(result.last().approved)
        assertEquals("ns", result.last().namespace)
        assertEquals("ns__demo", result.last().instanceKey)
        assertNull(result.last().iconDataUrl)
        assertFalse(result.toString().contains("private"))
    }

    @Test fun acceptsOnlyBoundedRasterDataAndRequiresSeparateToolUiApproval() = runTest {
        val icon = "data:image/png;base64,iVBORw0KGgoAAAAN"
        val item = plugin().put("iconDataUrl", icon)
        item.getJSONObject("manifest").put("mcpApps", JSONObject().put("ui", JSONObject()))
        val rpc = TaskRpc { channel, _ -> if (channel == manifest) capability() else reply(item) }
        val installed = rpc.installedPlugins(pc).single()
        assertEquals(icon, installed.iconDataUrl)
        assertFalse(installed.toString().contains(icon))
        assertTrue(installed.pageRestricted)
        item.put("uiCapabilityApproved", true)
        assertFalse(rpc.installedPlugins(pc).single().pageRestricted)
        for (invalid in listOf("file:///icon.png", "data:image/svg+xml;base64,PHN2Zy8+",
            icon.replace("png", "webp"), icon + "A".repeat(128 * 1024), icon + "@@")) {
            item.put("iconDataUrl", invalid)
            assertNull(rpc.installedPlugins(pc).single().iconDataUrl)
        }
    }

    @Test fun noSnapshotRequestWithoutUnambiguousEnabledCapability() = runTest {
        val allowed = JSONObject().put("id", "management:snapshot")
        val duplicate = capability()
        duplicate.getJSONArray("collections").getJSONObject(0).getJSONArray("actions").put(allowed)
        for (answer in listOf(
            capability().put("protocolVersion", 2), duplicate, JSONObject(),
            capability(JSONObject().put("id", "management:begin")),
            capability(JSONObject().put("id", "management:snapshot").put("disabled", true)),
            capability(JSONObject().put("id", "management:snapshot").put("disabled", "false"))
        )) {
            val rpc = TaskRpc { channel, _ -> assertEquals(manifest, channel); answer }
            assertTrue(runCatching { rpc.installedPlugins(pc) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun blocksOfflineSharedMobileAndRevokedSourcesBeforeAnyRequest() = runTest {
        val rpc = TaskRpc { _, _ -> error("Unexpected request") }
        for (target in listOf(pc.copy(online = false), pc.copy(enabled = false), pc.copy(platform = "android"),
            pc.copy(id = "share:demo"), pc.copy(id = "[shared]"), pc.copy(id = "a".repeat(129)))) {
            assertTrue(runCatching { rpc.installedPlugins(target) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun doesNotConfuseInvalidOrMisdirectedResponsesWithNoInstalledPlugins() = runTest {
        for (response in listOf(
            reply(plugin()).put("collectionId", "other"),
            reply(plugin()).put("actionId", "management:begin"),
            reply(plugin()).put("ok", false), reply(plugin(), plugin()),
            reply(plugin().put("enabled", "true")), reply(plugin().put("manifest", JSONObject())),
            reply(plugin().put("approval", JSONObject().put("state", "unknown"))),
            JSONObject().put("result", JSONObject().put("version", 2).put("ghosts", JSONArray())),
            JSONObject()
        )) {
            val rpc = TaskRpc { channel, _ -> if (channel == manifest) capability() else response }
            assertTrue(runCatching { rpc.installedPlugins(pc) }.exceptionOrNull() is IOException)
        }
        val empty = TaskRpc { channel, _ -> if (channel == manifest) capability() else reply() }
        assertTrue(empty.installedPlugins(pc).isEmpty())
    }

    @Test fun neverPublishesSensitiveMetadataOrRawErrors() = runTest {
        val row = plugin()
        row.getJSONObject("manifest").put("description", "token=private").put("author", "Bearer private")
        val rpc = TaskRpc { channel, _ -> if (channel == manifest) capability() else reply(row) }
        val item = rpc.installedPlugins(pc).single()
        assertNull(item.author)
        assertNull(item.description)
        val denied = LinkError("IPC_ERROR", "[PLUGIN_MANAGEMENT_OWNER_ONLY] private")
        assertEquals(tr(R.string.plugin_list_denied), pluginReadMessage(denied))
        assertEquals(tr(R.string.plugin_list_unsupported), pluginReadMessage(LinkError("CHANNEL_NOT_ALLOWED")))
        assertFalse(pluginReadMessage(IOException("private")).contains("private"))
    }

    @Test fun respectsCancellationWithoutFallbackOrOtherChannels() = runTest {
        val channels = mutableListOf<String>()
        val rpc = TaskRpc { channel, _ -> channels.add(channel); throw CancellationException() }
        assertTrue(runCatching { rpc.installedPlugins(pc) }.exceptionOrNull() is CancellationException)
        assertEquals(listOf(manifest), channels)
    }
}
