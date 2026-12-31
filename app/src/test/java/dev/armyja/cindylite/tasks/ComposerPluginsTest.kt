package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ComposerPluginsTest : LocalizedTest() {
    private fun catalog() = JSONArray("""[
        {"enabled":true,"namespace":null,"manifest":{"id":"one","name":"Example","command":"read"}},
        {"enabled":true,"namespace":"org","manifest":{"id":"two","name":"Example","command":"read"}},
        {"enabled":true,"manifest":{"id":"other","name":"Other","command":"note"}},
        {"enabled":false,"manifest":{"id":"disabled","command":"skip"}},
        {"enabled":true,"manifest":{"id":"broken","command":"invalid space"}}
    ]""")

    @Test fun duplicatesAreQualifiedAndChangingPluginPreservesDraft() = runBlocking {
        val rpc = TaskRpc { channel, args ->
            assertEquals("ghosts:composer-list", channel)
            assertEquals("/example", args.getString(0))
            assertTrue(args.getJSONObject(1).getBoolean("omitIcons"))
            catalog()
        }
        val plugins = rpc.composerPlugins("/example")
        assertEquals(listOf("\$read/@root", "\$read/org", "\$note"), plugins.map { it.token })
        val draft = plugins[1].insert("hello", plugins)
        assertEquals("\$read/org hello", draft)
        assertEquals("\$note hello", plugins.last().insert(draft, plugins))
        assertFalse(plugins.last().matches("\$notebook hello"))
        assertEquals("hello", rpc.pluginPrompt("hello", null, plugins.first()))
    }

    @Test fun onlySelectedInstalledInstanceIsUsedAndHistoryRetainsVisibleText() = runBlocking {
        var submitted = false
        val rpc = TaskRpc { channel, args ->
            when (channel) {
                "ghosts:composer-list" -> catalog()
                "local-db:sessions:get" -> JSONObject("""{"id":"s","agentKind":"codex","model":"test","planModeEnabled":true}""")
                "maker:input:enqueue" -> {
                    val item = args.getJSONObject(1)
                    assertTrue(item.getString("text").contains("\"ghost_id\":\"two\""))
                    assertTrue(item.getString("text").contains("\"namespace\":\"org\""))
                    assertEquals("\$read/org hello", item.getJSONObject("chatMessage").getString("content"))
                    assertTrue(item.getJSONObject("createOpts").getBoolean("planMode"))
                    submitted = true
                    JSONObject().put("accepted", true)
                }
                else -> error("unexpected")
            }
        }
        val selected = rpc.composerPlugins(null)[1]
        assertThrows(IOException::class.java) {
            runBlocking { rpc.pluginPrompt("\$read/org hello", null, selected.copy(id = "replaced")) }
        }
        assertFalse(submitted)
        TaskApi(rpc).send("s", "\$read/org hello", plugin = selected)
        assertTrue(submitted)
    }
}
