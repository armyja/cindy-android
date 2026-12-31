package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ModelOptionsTest : LocalizedTest() {
    private val row = JSONObject("""{"id":"current","model":"first","agentKind":"codex",
        "providerId":"chosen","effort":"low","permissionMode":"ask","fastMode":true}""")
    private val task = row.task()
    private val providers = JSONObject("""{"providers":[
        {"id":"another","name":"Another","connected":true,"routing":{"codex":{}},"models":{"codex":[{"id":"alternate"}]}},
        {"id":"chosen","connected":true,"routing":{"codex":{}},"models":{
        "pi":[{"id":"wrong-engine"}],"codex":[
            {"id":"first","name":"First","efforts":["low","high"],"defaultEffort":"low"},
            {"id":"second","efforts":["high"],"supportsFastMode":true},
            {"id":"hidden","defaultEnabled":false},{"id":"removed","disabled":true},
            {"id":"not-chat","mode":"embedding"}]}}]}""")
    private val caps = JSONObject().put("supportsModelWindowSwitchGuard", true).put("hasFastMode", true)
    private val perAgentCaps = mutableMapOf<String, JSONObject>()
    private val engines = JSONArray()
    private var pluginFailure = false
    private val antigravity = "acp-plugin:agy-acp:agy"
    private val gemini = "acp-plugin:gemini-cli:gemini"
    private val writes = mutableListOf<Pair<String, JSONArray>>()
    private var result = JSONObject()
    private var pending: JSONObject? = null
    private var pendingAfterWrite: JSONObject? = null
    private var persist = true
    private val another get() = providers.getJSONArray("providers").getJSONObject(0)
    private val chosen get() = providers.getJSONArray("providers").getJSONObject(1)

    private fun addDuplicate() {
        another.getJSONObject("models").getJSONArray("codex").put(
            JSONObject("""{"id":"first","name":"First","efforts":["low","medium"],"defaultEffort":"medium"}"""))
    }

    private fun addEngines() {
        caps.put("supportsSessionAgentSwitch", true)
        chosen.put("agents", JSONArray("""["codex","claude-code","pi","acp"]"""))
        chosen.getJSONObject("routing").put("claude-code", JSONObject()).put("pi", JSONObject()).put("acp", JSONObject())
        chosen.getJSONObject("models")
            .put("claude-code", JSONArray("""[{"id":"first","efforts":["low","max"],"supportsFastMode":true}]"""))
            .put("pi", JSONArray("""[{"id":"first","efforts":["low","medium"]},{"id":"private","defaultEnabled":false}]"""))
            .put("acp", JSONArray("""[{"id":"plugin-model"}]"""))
    }

    private fun addPlugins() {
        caps.put("supportsSessionAgentSwitch", true)
        chosen.put("agents", JSONArray("""["codex"]"""))
        engines.put(JSONObject("""{"providerId":"$antigravity","key":"agy-acp:agy",
            "name":"Google Gemini","harnessBrand":"antigravity","availability":{"state":"available"},
            "remoteUse":{"enabled":false},"permissionModes":[{"id":"ask"}],"defaultModelAllowed":false,
            "models":[{"id":"first","displayName":"Flash","efforts":["xhigh","bad","low"],"defaultEffort":"low"},
            {"id":"pro","displayName":"Pro","efforts":["high"]}]}"""))
        engines.put(JSONObject("""{"providerId":"$gemini","name":"Gemini CLI",
            "availability":{"state":"available"},"models":[]}"""))
    }

    private val api = ModelOptions { channel, args ->
        when (channel) {
            "local-db:sessions:get" -> JSONObject(row.toString())
            "maker:provider:list" -> providers
            "maker:get-capabilities" -> {
                assertNotEquals("acp", args.getString(0))
                perAgentCaps[args.getString(0)] ?: caps
            }
            "maker:list-plugin-engines" -> {
                assertEquals(0, args.length())
                if (pluginFailure) throw LinkError("CHANNEL_NOT_ALLOWED", "sensitive details")
                engines
            }
            "maker:get-session-agent-switch-intent" -> pending
            else -> {
                writes.add(channel to args)
                pendingAfterWrite?.let { pending = it }
                if (persist) when (channel) {
                    "maker:set-effort" -> row.put("effort", args.getString(1))
                    "maker:set-model" -> row.put("model", args.getString(1))
                        .put("providerId", if (row.string("agentKind") == "acp") row.get("providerId") else args.get(2))
                        .put("effort", args.getJSONObject(4).get("effort"))
                    "maker:switch-session-agent" -> row.put("model", args.getString(2))
                        .put("agentKind", if (args.getString(1) == "claude-code") "cc" else args.getString(1))
                        .put("providerId", args.get(3)).put("effort", args.get(4))
                }
                result
            }
        }
    }

    @Test fun mainPickerRequestsAvailableProvidersBeforeAnyRetainedModels() = runBlocking {
        val calls = mutableListOf<JSONObject>()
        val host = ModelOptions { channel, args ->
            when (channel) {
                "local-db:sessions:get" -> row
                "maker:get-capabilities" -> caps
                "maker:provider:list" -> {
                    val options = args.getJSONObject(0)
                    calls.add(options)
                    // Upstream retainedModel only returns disabled sources, never active OpenAI.
                    if (options.has("retainedModel")) JSONObject().put("providers", JSONArray())
                    else JSONObject("""{"deferredProviderIds":["disabled"],"providers":[
                        {"id":"openai","connected":true,"agents":["codex"],
                        "routing":{"codex":{"wireProtocol":"openai-responses"}},
                        "models":{"codex":[{"id":"first","efforts":["low","high"]},{"id":"second"}]}}
                    ]}""")
                }
                else -> error("Unexpected channel")
            }
        }
        row.put("providerId", "openai").put("activeTurnStartedAt", 1L)
        assertEquals(listOf("first", "second"), host.list(row.task()).map { it.model })
        assertFalse(calls.single().has("retainedModel"))
        assertTrue(calls.single().getJSONArray("capabilities").toString().contains("provider-picker-v1"))
    }

    @Test fun disabledRetainedProviderIsNeverOfferedAsAnActiveRoute() = runBlocking {
        val calls = mutableListOf<JSONObject>()
        val host = ModelOptions { channel, args ->
            when (channel) {
                "local-db:sessions:get" -> row
                "maker:get-capabilities" -> caps
                "maker:provider:list" -> {
                    val options = args.getJSONObject(0)
                    calls.add(options)
                    if (options.has("retainedModel")) {
                        providers.getJSONArray("providers").getJSONObject(1).put("suspended", true)
                        providers
                    } else JSONObject("""{"deferredProviderIds":["chosen"],"providers":[]}""")
                }
                else -> error("Unexpected channel")
            }
        }
        val error = runCatching { host.list(task) }.exceptionOrNull()
        assertTrue(error is ModelIssue && error.message.orEmpty().contains("停用"))
        assertEquals(2, calls.size)
        assertFalse(calls.first().has("retainedModel"))
        assertEquals("first", calls.last().getJSONObject("retainedModel").getString("modelId"))
    }

    @Test fun remoteDetailsAndMalformedResponsesAreNotDisplayed() = runBlocking {
        var failed = true
        val host = ModelOptions { channel, _ ->
            when (channel) {
                "local-db:sessions:get" -> row
                "maker:get-capabilities" -> caps
                "maker:provider:list" -> if (failed) throw LinkError("IPC_ERROR", "sensitive details")
                    else JSONObject().put("providers", "sensitive details")
                else -> error("Unexpected channel")
            }
        }
        repeat(2) {
            val error = runCatching { host.list(task) }.exceptionOrNull()
            assertTrue(error is ModelIssue)
            assertTrue(error?.message.orEmpty().contains("服务商列表"))
            assertFalse(error?.message.orEmpty().contains("sensitive"))
            failed = false
        }
    }

    @Test fun filtersRoutesAndVerifiesGuardedWrite() = runBlocking {
        val choices = api.list(task)
        assertEquals(listOf("alternate", "first", "second"), choices.map { it.model })
        assertEquals("chosen", choices.single { it.current }.providerId)
        val selection = api.select(task, choices.last(), "high")
        assertFalse(selection.deferred)
        val updated = selection.task
        assertEquals("second", updated.model)
        assertEquals("high", updated.effort)
        val (channel, args) = writes.single()
        assertEquals("maker:set-model", channel)
        assertEquals("chosen", args.getString(2))
        assertTrue(args.isNull(3))
        assertTrue(args.getJSONObject(4).getBoolean("fastMode"))
        assertFalse(args.getJSONObject(4).has("permissionMode"))
    }

    @Test fun sameEngineRebuildKeepsProviderAndNeverChangesPermission() = runBlocking {
        caps.put("supportsRemoteModelWindowRebuild", true).put("supportsSessionAgentSwitch", true)
        api.select(task, api.list(task).last(), "high")
        val (channel, args) = writes.single()
        assertEquals("maker:switch-session-agent", channel)
        assertEquals("codex", args.getString(1))
        assertEquals("chosen", args.getString(3))
        assertEquals(6, args.length())
    }

    @Test fun effortOnlyIsSingleScopedOperation() = runBlocking {
        val updated = api.select(task, api.list(task).single { it.current }, "high").task
        assertEquals("high", updated.effort)
        assertEquals("maker:set-effort", writes.single().first)
        assertTrue(writes.single().second.getJSONObject(2).getBoolean("taskChoice"))
    }

    @Test fun rejectsForgedOrStaleChoicesBeforeWriting() = runBlocking {
        val choice = api.list(task).last()
        assertTrue(runCatching { api.select(task, choice, "not-supported") }.exceptionOrNull() is IOException)
        assertTrue(runCatching { api.select(task, choice.copy(model = "wrong"), "high") }.exceptionOrNull() is IOException)
        row.put("providerId", "another")
        assertTrue(runCatching { api.select(task, choice, "high") }.exceptionOrNull() is IOException)
        assertTrue(writes.isEmpty())
    }

    @Test fun noSuccessWhenHostDidNotApply() = runBlocking {
        persist = false
        for (key in listOf("superseded", "sameEngineSuperseded", "contextWindowConfirmationRequired", "ignored", "unknown")) {
            result = JSONObject().put(key, true)
            val choice = api.list(task).last()
            assertTrue(runCatching { api.select(task, choice, "high") }.exceptionOrNull() is IOException)
        }
        assertEquals(5, writes.size)
    }

    @Test fun runningTaskListsAndChangesEffortWithoutStopping() = runBlocking {
        val running = row.put("activeTurnStartedAt", 1_000L).task()
        assertTrue(running.running)
        val choice = api.list(running).single { it.current }
        val selected = api.select(running, choice, "high")
        assertTrue(selected.task.running)
        assertEquals("high", selected.task.effort)
        assertFalse(selected.deferred)
        assertEquals("maker:set-effort", writes.single().first)
    }

    @Test fun deferredAckDoesNotPretendTheRunningModelChanged() = runBlocking {
        val running = row.put("activeTurnStartedAt", 1_000L).task()
        caps.put("supportsRemoteModelWindowRebuild", true).put("supportsSessionAgentSwitch", true)
        persist = false
        result.put("deferred", true).put("switched", false).put("model", "second")
        val choice = api.list(running).last()
        val selected = api.select(running, choice, "high")
        assertTrue(selected.deferred)
        assertEquals(running, selected.task)
        assertEquals("maker:switch-session-agent", writes.single().first)
        assertTrue(runCatching { api.select(running, choice, "high") }.isFailure)
        assertEquals(1, writes.size)
    }

    private fun pendingTarget() = JSONObject().put("targetAgentKind", "codex")
        .put("providerId", "chosen").put("model", "second").put("effort", "high")

    @Test fun pendingIsShownAndConcurrentChangeBlocksWrite() = runBlocking {
        caps.put("supportsSessionAgentSwitch", true)
        pending = pendingTarget()
        val list = api.list(task)
        assertEquals("second", list.single { it.pending }.model)
        assertEquals("high", list.single { it.pending }.pendingEffort)
        pending = null
        assertTrue(runCatching { api.select(task, list.single { it.current }, "high") }.isFailure)
        assertTrue(writes.isEmpty())
    }

    @Test fun rejectsOtherDevicesEnginesAndUnavailableRoutesWhileRunning() = runBlocking {
        val running = row.put("activeTurnStartedAt", 1_000L).task()
        caps.put("supportsSessionAgentSwitch", true)
        for (other in listOf(pendingTarget().put("agentDeviceId", "other"),
            pendingTarget().put("targetAgentKind", "pi"), pendingTarget().put("providerId", "another"))) {
            pending = other
            assertTrue(runCatching { api.list(running) }.isFailure)
        }
        pending = null
        val stale = api.list(running).last()
        val current = api.list(running).last()
        assertTrue(runCatching { api.select(running, stale, "high") }.isFailure)
        row.put("permissionMode", "auto")
        assertTrue(runCatching { api.select(running, current, "high") }.isFailure)
        assertTrue(writes.isEmpty())
    }

    @Test fun sameModelAndEffortOnAnotherProviderIsARealRouteChange() = runBlocking {
        addDuplicate()
        addDuplicate()
        providers.put("providerOrder", JSONArray().put("chosen").put("another"))
        val list = api.list(task)
        assertEquals(listOf("chosen", "another"), list.filter { it.model == "first" }.map { it.providerId })
        assertEquals("chosen", list.single { it.current }.providerId)
        val target = list.single { it.model == "first" && !it.current }
        assertEquals("Another", target.providerName)
        assertEquals(listOf("low", "medium"), target.efforts)
        assertEquals("medium", target.defaultEffort)
        assertTrue(runCatching { api.select(task, target, "high") }.isFailure)
        val selected = api.select(task, target, "low")
        assertFalse(selected.deferred)
        assertEquals("another", selected.task.providerId)
        val (channel, args) = writes.single()
        assertEquals("maker:set-model", channel)
        assertEquals("another", args.getString(2))
        assertFalse(args.getJSONObject(4).getBoolean("fastMode"))
    }

    @Test fun sameEngineRebuildCarriesExplicitNewRouteEvenWithoutEffort() = runBlocking {
        caps.put("supportsRemoteModelWindowRebuild", true).put("supportsSessionAgentSwitch", true)
        val selected = api.select(task, api.list(task).single { it.providerId == "another" }, "")
        assertEquals("another", selected.task.providerId)
        val (channel, args) = writes.single()
        assertEquals("maker:switch-session-agent", channel)
        assertEquals("codex", args.getString(1))
        assertEquals("alternate", args.getString(2))
        assertEquals("another", args.getString(3))
        assertTrue(args.isNull(4))
    }

    @Test fun implicitProviderStaysImplicitOnlyForSameDefaultRoute() = runBlocking {
        addDuplicate()
        another.put("id", "xd")
        chosen.put("id", "openai")
        val initial = row.put("providerId", JSONObject.NULL).task()
        val options = api.list(initial)
        assertEquals("openai", options.single { it.current }.providerId)
        val next = api.select(initial, options.single { it.model == "second" }, "high").task
        assertNull(next.providerId)
        assertTrue(writes.single().second.isNull(2))
        val explicit = api.list(next).single { it.providerId == "xd" && it.model == "first" }
        assertEquals("xd", api.select(next, explicit, "medium").task.providerId)
        assertEquals("xd", writes.last().second.getString(2))
    }

    @Test fun refusesToSwitchIfImplicitRouteOrTargetAvailabilityChanged() = runBlocking {
        addDuplicate()
        val initial = row.put("providerId", JSONObject.NULL).task()
        val list = api.list(initial)
        assertEquals("another", list.single { it.current }.providerId)
        providers.put("providerOrder", JSONArray().put("chosen").put("another"))
        assertTrue(runCatching { api.select(initial, list.last(), "high") }.isFailure)
        val target = api.list(initial).single { it.model == "first" && !it.current }
        another.getJSONObject("routing").getJSONObject("codex").put("disabled", true)
        assertTrue(runCatching { api.select(initial, target, "low") }.isFailure)
        assertTrue(writes.isEmpty())
    }

    @Test fun visibilityAndAvailabilityAreScopedToEachProvider() = runBlocking {
        addDuplicate()
        val models = another.getJSONObject("models").getJSONArray("codex")
        models.put(JSONObject("""{"id":"paid","availability":"requires_payment"}"""))
            .put(JSONObject("""{"id":"retired","status":"retired"}"""))
            .put(JSONObject("""{"id":"index","group":"embedding"}"""))
        providers.put("modelVisibilityOverrides", JSONObject().put("codex:another:first", false))
        assertEquals(listOf("alternate"), api.list(task).filter { it.providerId == "another" }.map { it.model })
        for (field in listOf("removed", "hidden", "suspended", "connected")) {
            another.put(field, field != "connected")
            assertTrue(api.list(task).all { it.providerId == "chosen" })
            another.put(field, field == "connected")
        }
    }

    @Test fun pendingSameNameOnDifferentProviderIsDistinctAndVerified() = runBlocking {
        addDuplicate()
        val running = row.put("activeTurnStartedAt", 100L).task()
        caps.put("supportsSessionAgentSwitch", true).put("supportsRemoteModelWindowRebuild", true)
        val target = api.list(running).single { it.model == "first" && !it.current }
        result.put("deferred", true).put("model", "first")
        persist = false
        pendingAfterWrite = pendingTarget().put("providerId", "another").put("model", "first").put("effort", "medium")
        val selected = api.select(running, target, "medium")
        assertTrue(selected.deferred)
        assertEquals("chosen", selected.task.providerId)
        val updated = api.list(running)
        assertEquals("chosen", updated.single { it.current }.providerId)
        assertEquals("another", updated.single { it.pending }.providerId)
        assertEquals("medium", updated.single { it.pending }.pendingEffort)
    }

    @Test fun matchingNameAloneCannotConfirmAnImmediateOrDeferredSwitch() = runBlocking {
        addDuplicate()
        caps.put("supportsSessionAgentSwitch", true)
        persist = false
        result.put("model", "first")
        for (case in listOf("unchanged", "unconfirmed", "wrong-pending", "wrong-receipt")) {
            pending = null
            val target = api.list(task).single { it.model == "first" && !it.current }
            result.put("deferred", case != "unchanged")
            if (case == "wrong-pending") pendingAfterWrite = pendingTarget().put("model", "first").put("effort", "low")
            if (case == "wrong-receipt") result.put("providerId", "chosen")
            assertTrue(case, runCatching { api.select(task, target, "low") }.exceptionOrNull() is ModelIssue)
        }
        assertEquals(4, writes.size)
    }

    @Test fun listsAllLocalEnginesWithoutWritingAndFiltersEachRoute() = runBlocking {
        addEngines()
        providers.getJSONArray("providers").put(JSONObject("""{
            "id":"local","connected":true,"agents":["pi"],"routing":{"pi":{},"codex":{}},
            "models":{"pi":[{"id":"shown","defaultEnabled":false},{"id":"text-embedding-3"},
                {"id":"voice","mode":"audio_speech"},{"id":"pi-hidden"},{"id":"rerank"},
                {"id":"image-chat","mode":"image_generation","supportsChatOutput":true}],
            "codex":[{"id":"not-advertised"}]}}"""))
        providers.put("modelVisibilityOverrides", JSONObject().put("pi:local:shown", true)
            .put("pi:local:pi-hidden", false))
        val list = api.list(task)
        assertEquals(setOf("claude-code", "pi", "codex"), list.filter { it.model == "first" }.map { it.agent }.toSet())
        assertEquals("codex", list.single { it.current }.agent)
        assertEquals(listOf("low", "max"), list.single { it.agent == "claude-code" }.efforts)
        assertEquals(listOf("shown", "image-chat"), list.filter { it.providerId == "local" }.map { it.model })
        assertTrue(list.none { it.agent == "acp" || it.model == "private" })
        chosen.getJSONObject("routing").getJSONObject("pi").put("disabled", true)
        another.put("subscriptionPoolAlias", true)
        assertTrue(api.list(task).none { it.providerId == "another" || it.agent == "pi" && it.providerId == "chosen" })
        assertTrue(writes.isEmpty())
    }

    @Test fun sameIdAndProviderOnNewEngineRequireOneExplicitLocalSwitch() = runBlocking {
        addEngines()
        caps.remove("supportsModelWindowSwitchGuard")
        perAgentCaps["claude-code"] = JSONObject().put("hasFastMode", true)
        result.put("agentKind", "claude-code").put("model", "first").put("switched", true)
        val target = api.list(task).single { it.agent == "claude-code" }
        val selection = api.select(task, target, "low")
        assertFalse(selection.deferred)
        assertEquals("claude-code", selection.task.agent)
        assertEquals("ask", row.getString("permissionMode"))
        val (channel, args) = writes.single()
        assertEquals("maker:switch-session-agent", channel)
        assertEquals("""["current","claude-code","first","chosen","low",false]""", args.toString())
    }

    @Test fun crossEngineProviderChangeUsesOriginalWireIdAndNoExtraSettings() = runBlocking {
        addEngines()
        another.getJSONObject("routing").put("pi", JSONObject())
        another.getJSONObject("models").put("pi", JSONArray("""[{"id":"xai/grok-4","mode":"chat"}]"""))
        assertTrue(api.list(task).none { it.providerId == "another" && it.agent == "pi" })
        another.put("agents", JSONArray("""["codex","pi"]"""))
        val target = api.list(task).single { it.providerId == "another" && it.agent == "pi" }
        val applied = api.select(task, target, "")
        assertEquals("pi", applied.task.agent)
        assertEquals("another", applied.task.providerId)
        val (channel, args) = writes.single()
        assertEquals("maker:switch-session-agent", channel)
        assertEquals("xai/grok-4", args.getString(2))
        assertEquals("another", args.getString(3))
        assertTrue(args.isNull(4))
        assertEquals(6, args.length())
    }

    @Test fun pendingEngineAndCurrentEngineCanShareProviderAndModel() = runBlocking {
        addEngines()
        val running = row.put("activeTurnStartedAt", 100L).task()
        val target = api.list(running).single { it.agent == "pi" }
        result.put("deferred", true).put("switched", false).put("agentKind", "pi").put("model", "first")
        persist = false
        pendingAfterWrite = pendingTarget().put("targetAgentKind", "pi").put("model", "first").put("effort", "medium")
        val selection = api.select(running, target, "medium")
        assertTrue(selection.deferred)
        assertEquals(running, selection.task)
        val list = api.list(running)
        assertEquals("codex", list.single { it.current }.agent)
        assertEquals("pi", list.single { it.pending }.agent)
        assertEquals("medium", list.single { it.pending }.pendingEffort)
        pending!!.put("targetAgentKind", "claude-code")
        assertTrue(runCatching { api.select(running, list.single { it.current }, "low") }.isFailure)
        assertEquals(1, writes.size)
    }

    @Test fun resolvesImplicitProviderByEngineAndSendsExplicitTarget() = runBlocking {
        addEngines()
        addDuplicate()
        chosen.put("id", "openai")
        another.put("id", "xd").put("agents", JSONArray("""["codex","pi"]"""))
        another.getJSONObject("routing").put("pi", JSONObject())
        another.getJSONObject("models").put("pi", JSONArray("""[{"id":"first"}]"""))
        pending = pendingTarget().put("targetAgentKind", "pi").put("providerId", JSONObject.NULL)
            .put("model", "first").put("effort", JSONObject.NULL)
        val implicit = row.put("providerId", JSONObject.NULL).task()
        val list = api.list(implicit)
        assertEquals("openai", list.single { it.current }.providerId)
        assertEquals("xd", list.single { it.pending }.providerId)
        pending = null
        val selected = api.select(implicit, api.list(implicit).single { it.agent == "pi" && it.providerId == "openai" }, "low")
        assertEquals("pi", selected.task.agent)
        assertEquals("openai", writes.single().second.getString(3))
    }

    @Test fun switchingIsGatedBySourceAndTargetRevalidation() = runBlocking {
        addEngines()
        for (support in listOf(false, "true", JSONObject.NULL)) {
            caps.put("supportsSessionAgentSwitch", support)
            assertTrue(api.list(task).all { it.agent == "codex" })
        }
        caps.put("supportsSessionAgentSwitch", true)
        val target = api.list(task).single { it.agent == "pi" }
        caps.put("supportsSessionAgentSwitch", false)
        assertTrue(runCatching { api.select(task, target, "low") }.isFailure)
        caps.put("supportsSessionAgentSwitch", true)
        perAgentCaps["pi"] = JSONObject("""{"providerContinuity":{"stale":true}}""")
        assertTrue(runCatching { api.select(task, target, "low") }.isFailure)
        perAgentCaps.clear()
        chosen.getJSONObject("routing").remove("pi")
        assertTrue(runCatching { api.select(task, target, "low") }.isFailure)
        row.put("source", "review")
        assertTrue(runCatching { api.list(task) }.isFailure)
        row.remove("source")
        row.put("remoteHostId", "ssh")
        assertTrue(runCatching { api.list(task) }.isFailure)
        assertTrue(writes.isEmpty())
    }

    @Test fun crossEngineReadbackNeedsTargetProofAndNeverRetriesWrites() = runBlocking {
        addEngines()
        persist = false
        for (case in listOf("unchanged", "missing-agent", "wrong-receipt", "wrong-pending", "wrong-session")) {
            pending = null
            pendingAfterWrite = null
            val target = api.list(task).single { it.agent == "pi" }
            result = JSONObject().put("model", "first").put("providerId", "chosen").put("deferred", case != "unchanged")
            when (case) {
                "wrong-receipt" -> result.put("agentKind", "codex")
                "wrong-pending", "wrong-session" -> {
                    result.put("agentKind", "pi")
                    pendingAfterWrite = pendingTarget().put("model", "first").put("effort", "low")
                        .put("targetAgentKind", if (case == "wrong-session") "pi" else "codex")
                        .put("sessionId", if (case == "wrong-session") "other" else task.id)
                }
            }
            assertTrue(case, runCatching { api.select(task, target, "low") }.isFailure)
            assertTrue(runCatching { api.select(task, target, "low") }.isFailure)
        }
        assertEquals(5, writes.size)
        assertTrue(writes.all { it.first == "maker:switch-session-agent" })
    }

    @Test fun pluginProvidersAreEnumeratedSeparatelyAndLegacyHostsKeepBuiltIns() = runBlocking {
        addPlugins()
        val options = api.list(task)
        val agy = options.single { it.providerId == antigravity && it.model == "first" }
        assertEquals("acp", agy.agent)
        assertEquals("Antigravity", agy.providerName)
        assertEquals("antigravity", agy.providerIcon.kind)
        assertEquals("Flash", agy.label)
        assertEquals(listOf("low", "xhigh"), agy.efforts)
        assertEquals("low", agy.defaultEffort)
        assertFalse(agy.current)
        assertNull(agy.unavailable)
        val cli = options.single { it.providerId == gemini }
        assertEquals("google", cli.providerIcon.kind)
        assertEquals("default", cli.model)
        assertNull(cli.unavailable)
        pluginFailure = true
        assertEquals(listOf("alternate", "first", "second"), api.list(task).map { it.model })
        assertTrue(writes.isEmpty())
    }

    @Test fun switchToPluginAndBackDoesNotSendPermissionOrUseAcpForCapabilities() = runBlocking {
        addPlugins()
        val cli = api.list(task).single { it.providerId == gemini }
        val plugin = api.select(task, cli, "").task
        assertEquals("acp", plugin.agent)
        assertEquals(gemini, plugin.providerId)
        assertEquals("maker:switch-session-agent", writes.single().first)
        assertEquals("""["current","acp","default","$gemini","",false]""", writes.single().second.toString())
        val builtin = api.list(plugin).single { it.agent == "codex" && it.model == "second" }
        val restored = api.select(plugin, builtin, "high").task
        assertEquals("codex", restored.agent)
        assertEquals("chosen", restored.providerId)
        assertEquals("ask", row.string("permissionMode"))
        assertEquals(2, writes.size)
        assertEquals("maker:switch-session-agent", writes.last().first)
        assertEquals(6, writes.last().second.length())
    }

    @Test fun samePluginSetsModelWithNullProviderAndAnotherPluginUsesSwitch() = runBlocking {
        addPlugins()
        val source = row.put("agentKind", "acp").put("providerId", antigravity).put("fastMode", false).task()
        val edited = api.select(source, api.list(source).single { it.model == "pro" }, "high").task
        val (method, args) = writes.single()
        assertEquals("maker:set-model", method)
        assertEquals("pro", args.getString(1))
        assertTrue(args.isNull(2) && args.isNull(3))
        assertEquals("high", args.getJSONObject(4).getString("effort"))
        assertFalse(args.getJSONObject(4).getBoolean("fastMode"))
        assertFalse(args.getJSONObject(4).has("permissionMode"))
        assertEquals(antigravity, edited.providerId)
        val cli = api.list(edited).single { it.providerId == gemini }
        assertEquals(gemini, api.select(edited, cli, "").task.providerId)
        assertEquals("maker:switch-session-agent", writes.last().first)
        assertEquals(2, writes.size)
    }

    @Test fun deferredPluginIntentIsMatchedToTheExactPluginAndSession() = runBlocking {
        addPlugins()
        val running = row.put("activeTurnStartedAt", 33L).task()
        val target = api.list(running).single { it.providerId == antigravity && it.model == "first" }
        result.put("deferred", true).put("agentKind", "acp").put("model", "first")
        persist = false
        pendingAfterWrite = JSONObject().put("targetAgentKind", "acp").put("providerId", antigravity)
            .put("model", "first").put("effort", "xhigh").put("fastMode", false)
        val selection = api.select(running, target, "xhigh")
        assertTrue(selection.deferred)
        assertEquals(running, selection.task)
        row.put("pluginEngineSwitchIntent", JSONObject().put("providerId", antigravity)
            .put("model", "first").put("effort", "xhigh"))
        val list = api.list(running)
        assertEquals("codex", list.single { it.current }.agent)
        assertEquals(antigravity, list.single { it.pending }.providerId)
        assertEquals("xhigh", list.single { it.pending }.pendingEffort)
        pending!!.put("agentDeviceId", "other")
        assertTrue(runCatching { api.list(running) }.isFailure)
        assertEquals(1, writes.size)
    }

    @Test fun pendingWithdrawalMustBeConfirmedBeforeWritingPluginModel() = runBlocking {
        addPlugins()
        val source = row.put("agentKind", "acp").put("providerId", antigravity).task()
        pending = pendingTarget()
        persist = false
        val target = api.list(source).single { it.model == "pro" }
        // An accepted switch receipt with the old intent still present cannot authorize set-model.
        result.put("agentKind", "acp").put("model", "pro")
        assertTrue(runCatching { api.select(source, target, "high") }.isFailure)
        assertEquals("maker:switch-session-agent", writes.single().first)
    }

    @Test fun incompatibleBuiltinPermissionDoesNotChangePluginSession() = runBlocking {
        addPlugins()
        val source = row.put("agentKind", "acp").put("providerId", antigravity).task()
        perAgentCaps["codex"] = JSONObject("""{"permissionModes":[{"id":"auto"}]}""")
        val target = api.list(source).single { it.model == "second" }
        assertTrue(runCatching { api.select(source, target, "high") }.isFailure)
        assertTrue(writes.isEmpty())
    }

    @Test fun blockedPluginsStayVisibleWithoutLeakingRawDetailsOrChangingPermissions() = runBlocking {
        addPlugins()
        val agy = engines.getJSONObject(0)
        val stale = api.list(task).single { it.model == "pro" }
        agy.put("permissionModes", JSONArray("""[{"id":"bypassPermissions"}]"""))
        assertTrue(runCatching { api.select(task, stale, "high") }.isFailure)
        val blocked = api.list(task).single { it.model == "pro" }
        assertTrue(blocked.unavailable.orEmpty().contains("权限"))
        assertTrue(runCatching { api.select(task, blocked, "high") }.isFailure)
        val cli = engines.getJSONObject(1)
        cli.put("availability", JSONObject().put("state", "unavailable").put("message", "sensitive data"))
        cli.put("defaultModelAllowed", false)
        val missing = api.list(task).single { it.providerId == gemini }
        assertNotNull(missing.unavailable)
        assertFalse(missing.unavailable.orEmpty().contains("sensitive"))
        assertTrue(runCatching { api.select(task, missing, "") }.isFailure)
        assertEquals("ask", row.string("permissionMode"))
        assertTrue(writes.isEmpty())
    }

    @Test fun foreignHiddenOrInvalidPluginRecordsCannotBeSelected() = runBlocking {
        addPlugins()
        engines.getJSONObject(0).put("hidden", true)
        engines.getJSONObject(1).put("deviceId", "other")
        for (id in listOf("untrusted", "acp-plugin:bad", "acp-plugin:p:e@other", "acp-plugin:p:bad id")) {
            engines.put(JSONObject().put("providerId", id).put("name", "Test")
                .put("availability", JSONObject().put("state", "available")))
        }
        assertTrue(api.list(task).none { it.agent == "acp" })
        val malformed = row.put("agentKind", "acp").put("providerId", "chosen").task()
        assertTrue(runCatching { api.list(malformed) }.isFailure)
        assertTrue(writes.isEmpty())
    }

    @Test fun brandKindTakesPrecedenceAndDuplicateConfigurationsAreDistinct() = runBlocking {
        chosen.put("logoKind", "mark-openai").put("customIcon", "https://example.invalid/icon")
        another.put("logoKind", "openai")
        val list = api.list(task)
        val one = list.single { it.current }.providerIcon
        val two = list.single { it.providerId == "another" }.providerIcon
        assertEquals("openai", one.kind)
        assertNull(one.pngBase64)
        assertNotEquals(one.badge, two.badge)
        assertNotEquals(one.hue, two.hue)
        assertEquals(one, list.single { it.model == "second" }.providerIcon)
        assertEquals("githubcopilot", providerIconInfo("github-copilot", "Work").kind)
        assertEquals("openrouter", providerIconInfo("openrouter", "Office").kind)
        assertEquals("google", providerIconInfo("openai", "Office", "mark-gemini").kind)
        assertNull(providerIconInfo("random", "One", "https://example.invalid/").kind)
    }

    @Test fun iconSourceIsRestrictedToSmallInline48PixelPng() {
        val base64 = "iVBORw0KGgoAAAANSUhEUgAAADAAAAAw" + "AAAA"
        fun parse(icon: String) = providerIconInfo("unknown", "One", customIcon = icon).pngBase64
        assertEquals(base64, parse("data:image/png;base64,$base64"))
        for (bad in listOf("file:/local", "https://example.invalid", "content://image", "data:image/svg+xml;base64,$base64",
            "data:image/png;base64,${base64.replace("ADAAAAAw", "ABAAAAAQ")}",
            "data:image/png;base64,$base64" + "A".repeat(16_384))) assertNull(parse(bad))
    }
}
