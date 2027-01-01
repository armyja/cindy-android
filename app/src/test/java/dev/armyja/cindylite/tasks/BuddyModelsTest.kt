package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BuddyModelsTest : LocalizedTest() {
    private val pc = Computer("pc", "Computer", "mac", true, true, false)
    private val target = BuddyModelTarget("pc", "writer",
        "00000000-0000-0000-0000-000000000001", "小安")

    private val fallback = JSONObject()
        .put("harness", "pi")
        .put("model", "fallback-test")
        .put("providerId", "fallback-provider")
        .put("effort", "low")
        .put("fastMode", false)

    private val initialChain = JSONArray()
        .put(JSONObject()
            .put("harness", "claude")
            .put("model", "claude-old")
            .put("providerId", "anthropic-test")
            .put("effort", "high")
            .put("fastMode", false))
        .put(fallback)

    private val pluginEngines = JSONArray()
        .put(JSONObject("""{"providerId":"acp-plugin:agy-acp:agy","key":"agy-acp:agy",
            "name":"Google Gemini","harnessBrand":"antigravity","availability":{"state":"available"},
            "remoteUse":{"enabled":false},"defaultModelAllowed":false,
            "models":[{"id":"gemini-partner-test","displayName":"Gemini Partner Test",
              "efforts":["low","high"],"defaultEffort":"high"}]}"""))
        .put(JSONObject("""{"providerId":"acp-plugin:gemini-cli:gemini","name":"Gemini CLI",
            "availability":{"state":"available"},
            "models":[{"id":"gemini-cli-test","displayName":"Gemini CLI Test"}]}"""))
        .put(JSONObject("""{"providerId":"acp-plugin:disabled:plugin","name":"Disabled Plugin",
            "suspended":true,"availability":{"state":"available"},
            "models":[{"id":"hidden-model"}]}"""))
        .put(JSONObject("""{"providerId":"acp-plugin:empty:plugin","name":"Empty Plugin",
            "availability":{"state":"available"},"defaultModelAllowed":false,
            "models":[]}"""))

    private val providers = JSONArray("""[
        {"id":"openai-test","name":"OpenAI Test","connected":true,"agents":["codex"],
         "routing":{"codex":{}},"models":{"codex":[
           {"id":"gpt-partner-test","name":"GPT Partner Test","efforts":["low","high"],"defaultEffort":"low"},
           {"id":"hidden-model","defaultEnabled":false},
           {"id":"embedding-model","mode":"embedding"}]}},
        {"id":"anthropic-test","name":"Anthropic Test","connected":true,"agents":["claude-code"],
         "routing":{"claude-code":{}},"models":{"claude-code":[
           {"id":"claude-partner-test","name":"Claude Partner Test","efforts":["high"]}]}},
        {"id":"offline-test","name":"Offline Test","connected":false,"agents":["codex"],
         "routing":{"codex":{}},"models":{"codex":[{"id":"offline-model"}]}}
    ]""")

    private inner class Host {
        var botId = "writer"
        var refBot = "writer"
        var revision = "rev-1"
        var followsDefault = false
        var modelChain = initialChain.toString()
        var accepts = true
        var actionDisabled = false
        var omitActionId = false
        var dropModelChainField = false
        var dropFollowsDefaultField = false
        var wrongFieldKind = false
        var modelsPrimitive = "form"
        var omitModelsBlock = false
        var failRead: Exception? = null
        var failInvoke: Exception? = null
        var persistInvoke = true
        var pluginFailure: Exception? = null
        var builtinFailure: Exception? = null
        var engines = JSONArray(pluginEngines.toString())
        var catalogs = JSONArray(providers.toString())
        var actionSeq = 0
        val calls = mutableListOf<Pair<String, JSONArray>>()
        var onInvoke: ((JSONObject) -> Unit)? = null

        fun actions(actionId: String?): JSONArray {
            val result = JSONArray()
            result.put(JSONObject().put("id", "restart-id").put("label", "Restart"))
            if (actionId != null) {
                val fields = JSONArray()
                if (!dropFollowsDefaultField) fields.put(JSONObject().put("id", "followsDefault")
                    .put("label", "Follow default").put("kind", if (wrongFieldKind) "text" else "toggle"))
                if (!dropModelChainField) fields.put(JSONObject().put("id", "modelChain")
                    .put("label", "Models").put("kind", if (wrongFieldKind) "toggle" else "multiline"))
                result.put(JSONObject().put("id", actionId).put("label", "Models")
                    .put("disabled", actionDisabled).put("fields", fields))
            }
            return result
        }

        fun resource(): JSONObject {
            val actionId = if (omitActionId) null else "action-${++actionSeq}"
            val result = JSONObject()
                .put("ref", JSONObject().put("collectionId", "teammates").put("kind", "bot").put("id", refBot))
                .put("revision", revision)
                .put("actions", actions(actionId))
            val blocks = JSONArray()
            if (!omitModelsBlock) {
                val data = JSONObject()
                    .put("acceptsModelSelection", accepts)
                    .put("values", JSONObject()
                        .put("followsDefault", followsDefault)
                        .put("modelChain", modelChain))
                if (actionId != null) data.put("actionId", actionId)
                blocks.put(JSONObject().put("id", "profile").put("primitive", "markdown")
                    .put("fallbackMarkdown", "Profile"))
                blocks.put(JSONObject().put("id", "models").put("primitive", modelsPrimitive)
                    .put("fallbackMarkdown", "Models").put("data", data))
            }
            result.put("blocks", blocks)
            return result
        }

        val rpc = TaskRpc { channel, args ->
            calls += channel to args
            when (channel) {
                "maker:remote-resources:get" -> {
                    failRead?.let { throw it }
                    resource()
                }
                "maker:remote-resources:invoke" -> {
                    failInvoke?.let { throw it }
                    val request = args.getJSONObject(0)
                    onInvoke?.invoke(request)
                    if (persistInvoke) {
                        val input = request.getJSONObject("input")
                        followsDefault = input.getBoolean("followsDefault")
                        modelChain = input.getString("modelChain")
                    }
                    JSONObject().put("effects", JSONArray())
                }
                "maker:list-plugin-engines" -> {
                    pluginFailure?.let { throw it }
                    engines
                }
                "maker:list-available-agents" -> {
                    builtinFailure?.let { throw it }
                    JSONArray().put("codex").put("claude-code").put("pi")
                }
                "maker:provider:list" -> {
                    builtinFailure?.let { throw it }
                    JSONObject().put("providers", catalogs).put("providerOrder", JSONArray().put("openai-test").put("anthropic-test"))
                }
                else -> throw AssertionError("Unexpected channel $channel")
            }
        }

        fun callsOf(channel: String) = calls.filter { it.first == channel }
    }

    private fun assertChoice(list: List<BuddyModelChoice>, provider: String, model: String,
                             harness: String, plugin: Boolean) {
        val found = list.singleOrNull { it.providerId == provider && it.model == model }
        assertNotNull("Missing $provider/$model", found)
        assertEquals(harness, found!!.harness)
        assertEquals(plugin, found.plugin)
    }

    @Test fun openingChatReadsOnlyTheBuddysRouteAndNeverListsOrChangesModels() = runBlocking {
        val host = Host()
        val (route, follows) = host.rpc.buddyModelStatus(pc, target)
        assertFalse(follows)
        assertEquals("claude-old", route?.model)
        assertEquals("high", route?.effort)
        assertEquals(listOf("maker:remote-resources:get"), host.calls.map { it.first })
        assertTrue(runCatching { host.rpc.buddyModelStatus(pc, target.copy(deviceId = "other")) }.isFailure)
        assertEquals(1, host.calls.size)
    }

    @Test fun loadsModelsFormAndRealPluginAndBuiltinCandidates() = runBlocking {
        val host = Host()
        val profile = host.rpc.readBuddyModels(pc, target)
        assertFalse(profile.followsDefault)
        assertTrue(profile.writable)
        assertEquals("rev-1", profile.revision)
        assertEquals(initialChain.length(), JSONArray(profile.modelChain).length())
        assertEquals("claude", profile.primary?.harness)
        assertEquals("claude-old", profile.primary?.model)
        assertEquals(4, profile.choices.size)
        assertChoice(profile.choices, "acp-plugin:agy-acp:agy", "gemini-partner-test", "acp", true)
        assertChoice(profile.choices, "acp-plugin:gemini-cli:gemini", "gemini-cli-test", "acp", true)
        assertChoice(profile.choices, "openai-test", "gpt-partner-test", "codex", false)
        assertChoice(profile.choices, "anthropic-test", "claude-partner-test", "claude", false)
        val antigravity = profile.choices.single { it.providerId == "acp-plugin:agy-acp:agy" }
        assertEquals("Antigravity", antigravity.providerName)
        assertEquals("antigravity", antigravity.providerIcon.kind)
        val gemini = profile.choices.single { it.providerId == "acp-plugin:gemini-cli:gemini" }
        assertEquals("google", gemini.providerIcon.kind)
        assertTrue(profile.choices.none { it.model == "hidden-model" || it.model == "embedding-model" ||
            it.model == "offline-model" || it.model == "should-hide" })

        val get = host.callsOf("maker:remote-resources:get").single().second
        val request = get.getJSONObject(0)
        assertEquals(1, request.getJSONObject("client").getInt("protocolVersion"))
        val primitives = request.getJSONObject("client").getJSONArray("primitives")
        assertTrue(primitives.toString().contains("form"))
        assertTrue(primitives.toString().contains("search"))
        assertTrue(primitives.toString().contains("companion-delete-keep-project"))
        val ref = request.getJSONObject("ref")
        assertEquals("teammates", ref.getString("collectionId"))
        assertEquals("bot", ref.getString("kind"))
        assertEquals("writer", ref.getString("id"))
        assertTrue(host.callsOf("maker:list-plugin-engines").single().second.length() == 0)
        assertEquals(1, host.callsOf("maker:list-available-agents").size)
        assertEquals(1, host.callsOf("maker:provider:list").size)
    }

    @Test fun chainEditorCanReadChoicesWithoutTouchingAnyBuddyResource() = runBlocking {
        val host = Host()
        val choices = host.rpc.readBuddyModelChoices()
        assertEquals(4, choices.size)
        assertChoice(choices, "acp-plugin:agy-acp:agy", "gemini-partner-test", "acp", true)
        assertChoice(choices, "openai-test", "gpt-partner-test", "codex", false)
        assertTrue(host.callsOf("maker:remote-resources:get").isEmpty())
        assertTrue(host.callsOf("maker:remote-resources:invoke").isEmpty())
        assertEquals(1, host.callsOf("maker:list-plugin-engines").size)
        assertEquals(1, host.callsOf("maker:list-available-agents").size)
        assertEquals(1, host.callsOf("maker:provider:list").size)
    }

    @Test fun levelIsValidatedAndCanChangeWithoutSwitchingTheBuddyModel() = runBlocking {
        val host = Host()
        val profile = host.rpc.readBuddyModels(pc, target)
        val selected = profile.choices.single { it.providerId == "acp-plugin:agy-acp:agy" }
        assertTrue(runCatching {
            host.rpc.saveBuddyModel(pc, target, profile, selected, effort = "unknown")
        }.isFailure)
        assertTrue(host.callsOf("maker:remote-resources:invoke").isEmpty())
        val low = host.rpc.saveBuddyModel(pc, target, profile, selected, effort = "low")
        assertEquals("low", low.primary?.effort)
        assertEquals("high", host.rpc.saveBuddyModel(pc, target, low, selected, effort = "high").primary?.effort)
    }

    @Test fun saveUsesLatestActionIdOnlyTwoFieldsAndVerifiesReadback() = runBlocking {
        val host = Host()
        val profile = host.rpc.readBuddyModels(pc, target)
        val selected = profile.choices.single { it.providerId == "acp-plugin:agy-acp:agy" }
        var invoked: JSONObject? = null
        host.onInvoke = { invoked = it }
        val updated = host.rpc.saveBuddyModel(pc, target, profile, selected)
        val request = requireNotNull(invoked)
        assertEquals("teammates", request.getString("collectionId"))
        assertEquals("action-2", request.getString("actionId"))
        val ref = request.getJSONObject("resourceRef")
        assertEquals("teammates", ref.getString("collectionId"))
        assertEquals("bot", ref.getString("kind"))
        assertEquals("writer", ref.getString("id"))
        val input = request.getJSONObject("input")
        assertEquals(setOf("followsDefault", "modelChain"), input.keys().asSequence().toSet())
        assertFalse(input.getBoolean("followsDefault"))
        val chain = JSONArray(input.getString("modelChain"))
        assertEquals(2, chain.length())
        val first = chain.getJSONObject(0)
        assertEquals("acp", first.getString("harness"))
        assertEquals(selected.model, first.getString("model"))
        assertEquals(selected.providerId, first.getString("providerId"))
        assertEquals("high", first.getString("effort"))
        assertFalse(first.getBoolean("fastMode"))
        assertEquals(fallback.toString(), chain.getJSONObject(1).toString())
        assertFalse(profile.primary?.model == first.getString("model"))

        assertFalse(updated.followsDefault)
        assertEquals("rev-1", updated.revision)
        assertEquals("acp", updated.primary?.harness)
        assertEquals(selected.model, updated.primary?.model)
        assertEquals(selected.providerId, updated.primary?.providerId)
        assertEquals("action-3", updated.actionId)
        assertTrue(updated.writable)
        val returned = JSONArray(updated.modelChain)
        assertEquals(fallback.toString(), returned.getJSONObject(1).toString())
        assertEquals(1, host.callsOf("maker:remote-resources:invoke").size)
        assertEquals(3, host.callsOf("maker:remote-resources:get").size)
    }

    @Test fun rejectsWrongHostAndChangedSettingsOrCandidatesBeforeAnyWrite() = runBlocking {
        val host = Host()
        val profile = host.rpc.readBuddyModels(pc, target)
        val selected = profile.choices.single { it.providerId == "acp-plugin:agy-acp:agy" }

        for (bad in listOf(
            Triple(pc.copy(id = "other"), target, R.string.buddy_models_offline),
            Triple(pc.copy(online = false), target, R.string.buddy_models_offline),
            Triple(pc.copy(enabled = false), target, R.string.buddy_models_offline),
            Triple(pc, target.copy(deviceId = "other"), R.string.buddy_models_offline)
        )) {
            val before = host.calls.size
            val error = runCatching { host.rpc.saveBuddyModel(bad.first, bad.second, profile, selected) }
                .exceptionOrNull()
            assertTrue(error is BuddyModelIssue)
            assertEquals(tr(bad.third), error?.message)
            assertEquals(before, host.calls.size)
        }

        host.revision = "rev-2"
        var error = runCatching { host.rpc.saveBuddyModel(pc, target, profile, selected) }.exceptionOrNull()
        assertEquals(tr(R.string.buddy_models_changed), error?.message)
        assertTrue(host.callsOf("maker:remote-resources:invoke").isEmpty())

        host.revision = "rev-1"
        host.followsDefault = true
        error = runCatching { host.rpc.saveBuddyModel(pc, target, profile, selected) }.exceptionOrNull()
        assertEquals(tr(R.string.buddy_models_changed), error?.message)
        assertTrue(host.callsOf("maker:remote-resources:invoke").isEmpty())

        host.followsDefault = false
        host.engines = JSONArray()
        error = runCatching { host.rpc.saveBuddyModel(pc, target, profile, selected) }.exceptionOrNull()
        assertEquals(tr(R.string.buddy_models_choice_missing), error?.message)
        assertTrue(host.callsOf("maker:remote-resources:invoke").isEmpty())
    }

    @Test fun unsupportedFormsAndActionsAreReadOnlyAndNeverWrite() = runBlocking {
        val host = Host()
        host.accepts = false
        var profile = host.rpc.readBuddyModels(pc, target)
        assertFalse(profile.writable)
        assertEquals(tr(R.string.buddy_models_readonly), profile.readOnlyReason)
        val choice = profile.choices.first()
        var error = runCatching { host.rpc.saveBuddyModel(pc, target, profile, choice) }.exceptionOrNull()
        assertEquals(tr(R.string.buddy_models_readonly), error?.message)
        assertTrue(host.callsOf("maker:remote-resources:invoke").isEmpty())

        host.accepts = true
        host.actionDisabled = true
        profile = host.rpc.readBuddyModels(pc, target)
        assertFalse(profile.writable)
        host.actionDisabled = false
        host.omitActionId = true
        profile = host.rpc.readBuddyModels(pc, target)
        assertFalse(profile.writable)
        host.omitActionId = false
        host.dropModelChainField = true
        profile = host.rpc.readBuddyModels(pc, target)
        assertFalse(profile.writable)
        host.dropModelChainField = false
        host.wrongFieldKind = true
        profile = host.rpc.readBuddyModels(pc, target)
        assertFalse(profile.writable)
        assertEquals(tr(R.string.buddy_models_readonly), profile.readOnlyReason)
        assertTrue(host.callsOf("maker:remote-resources:invoke").isEmpty())

        host.wrongFieldKind = false
        host.modelsPrimitive = "markdown"
        error = runCatching { host.rpc.readBuddyModels(pc, target) }.exceptionOrNull()
        assertEquals(tr(R.string.buddy_models_unsupported), error?.message)
        host.modelsPrimitive = "form"
        host.omitModelsBlock = true
        error = runCatching { host.rpc.readBuddyModels(pc, target) }.exceptionOrNull()
        assertEquals(tr(R.string.buddy_models_unsupported), error?.message)
    }

    @Test fun rejectsMismatchedRefMalformedSettingsAndInvalidChoice() = runBlocking {
        val host = Host()
        val profile = host.rpc.readBuddyModels(pc, target)
        host.refBot = "other"
        var error = runCatching { host.rpc.readBuddyModels(pc, target) }.exceptionOrNull()
        assertTrue(error is BuddyModelIssue)
        assertEquals(tr(R.string.buddy_models_invalid), error?.message)

        host.refBot = "writer"
        host.modelChain = "not-json"
        error = runCatching { host.rpc.readBuddyModels(pc, target) }.exceptionOrNull()
        assertEquals(tr(R.string.buddy_models_invalid_chain), error?.message)

        host.modelChain = "{}"
        error = runCatching { host.rpc.readBuddyModels(pc, target) }.exceptionOrNull()
        assertEquals(tr(R.string.buddy_models_invalid_chain), error?.message)

        host.modelChain = initialChain.toString()
        val badChoice = profile.choices.first().copy(model = "forged")
        error = runCatching { host.rpc.saveBuddyModel(pc, target, profile, badChoice) }.exceptionOrNull()
        assertEquals(tr(R.string.buddy_models_choice_missing), error?.message)
        assertTrue(host.callsOf("maker:remote-resources:invoke").isEmpty())
    }

    @Test fun writeFailureAndFailedReadbackAreNotRetriedAndNeverLeakHostDetails() = runBlocking {
        val host = Host()
        var profile = host.rpc.readBuddyModels(pc, target)
        val selected = profile.choices.single { it.providerId == "acp-plugin:agy-acp:agy" }

        host.failInvoke = LinkError("PRECONDITION_FAILED", "private details")
        var error = runCatching { host.rpc.saveBuddyModel(pc, target, profile, selected) }.exceptionOrNull()
        assertEquals(tr(R.string.buddy_models_changed), error?.message)
        assertFalse(error?.message.orEmpty().contains("private"))
        assertEquals(1, host.callsOf("maker:remote-resources:invoke").size)

        host.failInvoke = null
        host.calls.clear()
        profile = host.rpc.readBuddyModels(pc, target)
        val selectedAgain = profile.choices.single { it.providerId == "acp-plugin:agy-acp:agy" }
        host.persistInvoke = false
        error = runCatching { host.rpc.saveBuddyModel(pc, target, profile, selectedAgain) }.exceptionOrNull()
        assertEquals(tr(R.string.buddy_models_unconfirmed), error?.message)
        assertEquals(1, host.callsOf("maker:remote-resources:invoke").size)
        assertEquals(3, host.callsOf("maker:remote-resources:get").size)
    }

    @Test fun optionalCatalogFailuresDoNotHideOtherSourcesAndCancellationIsPreserved() = runBlocking {
        val host = Host()
        host.pluginFailure = LinkError("CHANNEL_NOT_ALLOWED", "private")
        var profile = host.rpc.readBuddyModels(pc, target)
        assertEquals(2, profile.choices.size)
        assertTrue(profile.choices.all { !it.plugin })

        host.pluginFailure = null
        host.builtinFailure = LinkError("CHANNEL_NOT_ALLOWED", "private")
        profile = host.rpc.readBuddyModels(pc, target)
        assertEquals(2, profile.choices.size)
        assertTrue(profile.choices.all { it.plugin })

        val cancelled = TaskRpc { _, _ -> throw CancellationException("stop") }
        assertTrue(runCatching { cancelled.readBuddyModels(pc, target) }.exceptionOrNull() is CancellationException)
    }
}
