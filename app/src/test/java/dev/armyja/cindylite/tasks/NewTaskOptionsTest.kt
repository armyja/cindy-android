package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NewTaskOptionsTest : LocalizedTest() {
    private val available = JSONArray("""["claude-code","codex","pi"]""")
    private val caps = JSONObject()
    private val defaults = JSONObject()
    private val providers = JSONArray("""[
        {"id":"one","connected":true,"name":"One","routing":{"codex":{},"pi":{}},
          "agents":["codex","pi"],"models":{
          "codex":[{"id":"same","efforts":["low","high"],"defaultEffort":"low"},
                   {"id":"hidden","defaultEnabled":false},{"id":"speech","mode":"audio"}],
          "pi":[{"id":"same"}]}},
        {"id":"two","connected":true,"agents":["codex","claude-code"],
          "routing":{"codex":{},"claude-code":{}},
          "models":{"codex":[{"id":"same","newSessionDefault":["codex"]}],
                    "claude-code":[{"id":"claude-model"}]}}
    ]""")
    private val catalog = JSONObject().put("providers", providers)
    private val plugins = JSONArray()
    private val rpc = TaskRpc { channel, args ->
        when (channel) {
            "maker:list-available-agents" -> available
            "maker:get-capabilities" -> {
                assertTrue(args.getString(0) in builtinAgents)
                caps
            }
            "maker:get-new-maker-defaults" -> defaults
            "maker:list-plugin-engines" -> plugins
            "maker:provider:list" -> {
                val request = args.getJSONObject(0)
                assertFalse(request.has("retainedModel"))
                assertTrue(request.getJSONArray("capabilities").toString().contains("provider-picker-v1"))
                catalog
            }
            else -> throw AssertionError("Unexpected RPC $channel")
        }
    }

    private suspend fun invalid(block: suspend () -> Unit) {
        assertTrue(runCatching { block() }.exceptionOrNull() is ModelIssue)
    }

    @Test fun newTaskKeepsExplicitBotReferencesOnTheFirstMessage() = runTest {
        var first: JSONObject? = null
        val api = TaskApi { channel, args ->
            when (channel) {
                "maker:remote-resources:list" -> mentionRoster()
                "maker:session:create-and-enqueue" -> {
                    val request = args.getJSONObject(0)
                    first = request.getJSONObject("firstMessage")
                    JSONObject().put("status", "accepted").put("sessionId", request.getString("id"))
                }
                else -> rpc.invoke(channel, args)
            }
        }
        val choice = readNewTaskOptions(rpc, "codex", "auto").single { it.model.providerId == "one" && it.model.agent == "codex" }
        api.create(" @Mia help", null, choice, "high", "auto", listOf(BuddyReference(1, 5, "bot_2", "Mia")))
        assertEquals("bot_2", requireNotNull(first).getJSONArray("agentReferences").getJSONObject(0).getString("botId"))
        assertEquals("[Mia](cindy://bot/bot_2) help", requireNotNull(first).getString("text"))
    }

    @Test fun chosenRouteAndPermissionReachTheFirstMessageWithoutDefaultSubstitution() = runTest {
        plugins.put(JSONObject("""{"providerId":"acp-plugin:gemini:cli","name":"Gemini",
            "availability":{"state":"available"},"permissionModes":[{"id":"ask"}],"models":[]}"""))
        val requests = mutableListOf<JSONObject>()
        val api = TaskApi { channel, args ->
            if (channel == "maker:session:create-and-enqueue") {
                val request = args.getJSONObject(0)
                requests += request
                JSONObject().put("status", "accepted").put("sessionId", request.getString("id"))
            } else rpc.invoke(channel, args)
        }
        val choices = readNewTaskOptions(rpc, "codex", "auto")
        val builtin = choices.single { it.model.providerId == "one" && it.model.agent == "codex" }
        val plugin = choices.single { it.model.agent == "acp" }
        api.create("start", " /repo ", builtin, "high", "bypassPermissions")
        api.create("hello", "  ", plugin, "", "ask")
        assertEquals(2, requests.size)
        for ((index, request) in requests.withIndex()) {
            val route = if (index == 0) builtin.model else plugin.model
            val mode = if (index == 0) "bypassPermissions" else "ask"
            val first = request.getJSONObject("firstMessage")
            val options = first.getJSONObject("createOpts")
            assertEquals(route.agent, request.getString("agentKind"))
            assertEquals(if (index == 0) "codex" else "claude-code", options.getString("agentKind"))
            assertEquals(if (index == 0) "project" else "dialogue", request.getString("workspaceKind"))
            assertEquals(if (index == 0) "/repo" else "", request.optString("workingDir"))
            assertEquals(mode, first.getString("permissionMode"))
            for (obj in listOf(request, options)) {
                assertEquals(mode, obj.getString("permissionMode"))
                assertEquals(route.providerId, obj.getString("providerId"))
                assertEquals(route.model, obj.getString("model"))
                assertEquals(if (index == 0) "high" else "", obj.getString("effort"))
            }
        }
        invalid { api.create("bad", null, plugin, "", "bypassPermissions") }
        providers.getJSONObject(0).put("connected", false)
        invalid { api.create("bad", null, builtin, "high", "auto") }
        assertEquals(2, requests.size)
    }

    @Test fun sameModelAcrossEnginesAndProvidersIsDistinctAndExactHostChoiceWins() = runTest {
        val initial = readNewTaskOptions(rpc, "codex", "auto")
        assertEquals(4, initial.size)
        assertEquals("two", initial.single { it.preferred }.model.providerId)
        assertTrue(initial.single { it.model.agent == "claude-code" }.permissions.contains("acceptEdits"))
        assertFalse(initial.single { it.model.agent == "pi" }.permissions.contains("acceptEdits"))
        defaults.put("providerId", "one").put("model", "same").put("effort", "high")
            .put("permissionMode", "bypassPermissions")
        val recent = readNewTaskOptions(rpc, "codex", "").single { it.preferred }
        assertEquals("codex", recent.model.agent)
        assertEquals("one", recent.model.providerId)
        assertEquals("high", recent.model.defaultEffort)
        assertEquals("auto", recent.preferredPermission)
        validateNewTaskOption(rpc, recent, "high", "auto")
    }

    @Test fun onlyExplicitSelectionCanDefaultToFullAccessAndAskUsesTheWireId() = runTest {
        caps.put("permissionModes", JSONArray("""[{"id":"bypassPermissions"},{"id":"default"}]"""))
        for (requested in listOf("auto", "ask", "unknown")) {
            val row = readNewTaskOptions(rpc, "pi", requested).single { it.preferred }
            assertEquals("default", row.preferredPermission)
            validateNewTaskOption(rpc, row, "", "default")
            invalid { validateNewTaskOption(rpc, row, "", "ask") }
        }
        val explicit = readNewTaskOptions(rpc, "pi", "bypassPermissions").single { it.preferred }
        assertEquals("bypassPermissions", explicit.preferredPermission)
        caps.put("permissionModes", JSONArray("""[{"id":"bypassPermissions"}]"""))
        invalid { readNewTaskOptions(rpc, "pi", "auto") }
        validateNewTaskOption(rpc, explicit, "", "bypassPermissions")
    }

    @Test fun staleCatalogAndMissingEffortOrProviderBlockCreationWithoutSubstitution() = runTest {
        val row = readNewTaskOptions(rpc, "codex", "auto")
            .single { it.model.agent == "codex" && it.model.providerId == "one" }
        invalid { validateNewTaskOption(rpc, row, "", "auto") }
        invalid { validateNewTaskOption(rpc, row, "unknown", "auto") }
        invalid { validateNewTaskOption(rpc, row, "high", "acceptEdits") }
        catalog.put("providerContinuity", JSONObject().put("stale", true))
        invalid { validateNewTaskOption(rpc, row, "high", "auto") }
        catalog.remove("providerContinuity")
        val provider = providers.getJSONObject(0)
        provider.put("connected", false)
        invalid { validateNewTaskOption(rpc, row, "high", "auto") }
        provider.put("connected", true)
        provider.getJSONObject("models").getJSONArray("codex").getJSONObject(0)
            .put("efforts", JSONArray().put("low"))
        invalid { validateNewTaskOption(rpc, row, "high", "auto") }
        validateNewTaskOption(rpc, row, "low", "auto")
        caps.put("permissionModes", JSONArray("""[{"id":"ask"}]"""))
        invalid { validateNewTaskOption(rpc, row, "low", "auto") }
    }

    @Test fun onlyEnabledRoutesAndVisibleModelsForAvailableEnginesAreListed() = runTest {
        providers.getJSONObject(0).getJSONObject("routing").getJSONObject("pi").put("disabled", true)
        providers.getJSONObject(1).put("agents", JSONArray().put("claude-code"))
        available.remove(0)
        catalog.put("modelVisibilityOverrides", JSONObject().put("codex:one:same", false).put("codex:one:hidden", true))
        val row = readNewTaskOptions(rpc, "codex", "ask").single()
        assertEquals("hidden", row.model.model)
        providers.getJSONObject(0).put("subscriptionPoolAlias", true)
        invalid { readNewTaskOptions(rpc, "codex", "ask") }
    }

    @Test fun standaloneLocalPluginsWorkWithoutBuiltinsAndValidateTheirOwnPermissions() = runTest {
        val agy = JSONObject("""{"providerId":"acp-plugin:agy-acp:agy","key":"agy-acp:agy",
            "name":"Google Gemini","harnessBrand":"antigravity","availability":{"state":"available"},
            "remoteUse":{"enabled":false},"defaultModelAllowed":false,
            "defaultPermissionMode":"bypassPermissions","permissionModes":[{"id":"bypassPermissions"},{"id":"ask"}],
            "models":[{"id":"pro","displayName":"Pro","efforts":["high","bad","low"],"defaultEffort":"high"}]}""")
        val gemini = JSONObject("""{"providerId":"acp-plugin:gemini:cli","name":"Gemini CLI",
            "availability":{"state":"available"},"models":[]}""")
        plugins.put(agy).put(gemini)
        for ((index, field) in listOf("deviceId", "hidden", "suspended", "boundByokModels").withIndex()) {
            plugins.put(JSONObject(gemini.toString()).put("providerId", "acp-plugin:other$index:cli").put(field, true))
        }
        val pluginOnly = TaskRpc { channel, args ->
            if (channel == "maker:list-available-agents") throw LinkError("CHANNEL_NOT_ALLOWED")
            rpc.invoke(channel, args)
        }
        val rows = readNewTaskOptions(pluginOnly, "acp", "auto")
        assertEquals(2, rows.size)
        val active = rows.single { it.preferred }
        assertEquals("Antigravity", active.model.providerName)
        assertEquals(listOf("low", "high"), active.model.efforts)
        assertEquals("ask", active.preferredPermission)
        val other = rows.single { !it.preferred }
        assertEquals("default", other.model.model)
        validateNewTaskOption(rpc, other, "", "ask")
        validateNewTaskOption(rpc, active, "low", "ask")
        agy.put("suspended", true)
        invalid { validateNewTaskOption(rpc, active, "low", "ask") }
        gemini.put("defaultModelAllowed", false)
        invalid { validateNewTaskOption(rpc, other, "", "ask") }
    }

    @Test fun transportDetailsAreNotDisplayedAndCancellationIsPreserved() = runTest {
        val failed = TaskRpc { _, _ -> throw LinkError("OFFLINE", "private detail") }
        val error = runCatching { readNewTaskOptions(failed, "pi", "") }.exceptionOrNull()
        assertTrue(error is ModelIssue)
        assertFalse(error!!.message!!.contains("private detail"))
        val cancelled = TaskRpc { _, _ -> throw CancellationException("cancel") }
        assertTrue(runCatching { readNewTaskOptions(cancelled, "codex", "auto") }
            .exceptionOrNull() is CancellationException)
    }
}
