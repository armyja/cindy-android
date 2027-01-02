package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelFavoriteCatalogTest : LocalizedTest() {
    private fun codexProvider(
        id: String = "openai",
        extra: JSONObject.() -> Unit = {},
        modelExtra: JSONObject.() -> Unit = {}
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("name", "Provider $id")
        .put("connected", true)
        .put("agents", JSONArray().put("codex"))
        .put("routing", JSONObject().put("codex", JSONObject().put("disabled", false)))
        .put(
            "models", JSONObject().put(
                "codex", JSONArray().put(
                    JSONObject()
                        .put("id", "m1")
                        .put("name", "Model 1")
                        .put("mode", "chat")
                        .put("efforts", JSONArray().put("low").put("high"))
                        .put("defaultEffort", "high")
                        .apply(modelExtra)
                )
            )
        )
        .apply(extra)

    private fun claudeProvider(
        id: String = "anthropic",
        modelExtra: JSONObject.() -> Unit = {}
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("name", "Claude")
        .put("connected", true)
        .put("agents", JSONArray().put("claude-code"))
        .put("routing", JSONObject().put("claude-code", JSONObject().put("disabled", false)))
        .put(
            "models", JSONObject().put(
                "claude-code", JSONArray().put(
                    JSONObject()
                        .put("id", "c1")
                        .put("name", "Claude 1")
                        .put("mode", "chat")
                        .put("efforts", JSONArray().put("high"))
                        .put("defaultEffort", "high")
                        .apply(modelExtra)
                )
            )
        )

    private fun pluginEngine(
        providerId: String = "acp-plugin:demo:engine",
        extra: JSONObject.() -> Unit = {}
    ): JSONObject = JSONObject()
        .put("providerId", providerId)
        .put("name", "Demo Plugin")
        .put("availability", JSONObject().put("state", "available"))
        .put("permissionModes", JSONArray().put(JSONObject().put("id", "auto")))
        .put("models", JSONArray().put(JSONObject().put("id", "pm1").put("displayName", "Plugin Model")))
        .apply(extra)

    @Test fun modelOptionsMatchesEffectiveSpeedInheritanceAndRejectsSourceChangeOnSelect() = runTest {
        val shareProvider = codexProvider(
            id = "share-p",
            extra = {
                put(
                    "favoriteSource",
                    JSONObject()
                        .put("shareId", "share-1")
                        .put("memberId", "mem-1")
                        .put("providerId", "share-p")
                        .put("region", "global")
                )
            }
        )
        val badShareProvider = codexProvider(id = "share:missing-meta", extra = {})
        val fastProvider = codexProvider(
            id = "openai",
            modelExtra = {
                put("supportsFastMode", true)
                put("supportsUltrafastMode", true)
            }
        )
        val sameEngineFastProvider = codexProvider(
            id = "other-fast",
            modelExtra = {
                put("supportsFastMode", true)
                put("supportsUltrafastMode", false)
            }
        )
        val sameEngineUltraProvider = codexProvider(
            id = "other-ultra",
            modelExtra = {
                put("supportsFastMode", true)
                put("supportsUltrafastMode", true)
            }
        )
        val crossEngineFastProvider = claudeProvider(
            id = "anthropic",
            modelExtra = { put("supportsFastMode", true) }
        )

        val task = Task("t1", "Task", null, "codex", "m1", 1L, false, "", providerId = "openai", effort = "high")
        var sessionFast: Any = "ultrafast"
        var pendingIntent: Any = JSONObject.NULL
        var currentShareRegion = "global"
        val writes = mutableListOf<String>()
        val rpc = TaskRpc { channel, _ ->
            when (channel) {
                "local-db:sessions:get" -> JSONObject()
                    .put("id", "t1")
                    .put("agentKind", "codex")
                    .put("providerId", "openai")
                    .put("model", "m1")
                    .put("effort", "high")
                    .put("permissionMode", "ask")
                    .put("fastMode", sessionFast)
                "maker:get-capabilities" -> JSONObject()
                    .put("agentKind", "codex")
                    .put("supportsSessionAgentSwitch", true)
                    .put("supportsModelWindowSwitchGuard", true)
                    .put("hasFastMode", true)
                "maker:provider:list" -> {
                    val dynamicShare = codexProvider(
                        id = "share-p",
                        extra = {
                            put(
                                "favoriteSource",
                                JSONObject()
                                    .put("shareId", "share-1")
                                    .put("memberId", "mem-1")
                                    .put("providerId", "share-p")
                                    .put("region", currentShareRegion)
                            )
                        }
                    )
                    JSONObject().put(
                        "providers",
                        JSONArray()
                            .put(fastProvider)
                            .put(sameEngineFastProvider)
                            .put(sameEngineUltraProvider)
                            .put(crossEngineFastProvider)
                            .put(dynamicShare)
                            .put(badShareProvider)
                    )
                }
                "maker:list-plugin-engines" -> JSONArray().put(pluginEngine())
                "maker:get-session-agent-switch-intent" -> pendingIntent
                "maker:switch-session-agent", "maker:set-model", "maker:set-effort" -> {
                    writes += channel
                    error("write must not run")
                }
                else -> error("unexpected $channel")
            }
        }
        val modelOptions = ModelOptions(rpc)
        val list = modelOptions.list(task)
        val current = list.single { it.providerId == "openai" }
        val sameEngineUltra = list.single { it.providerId == "other-ultra" }
        val sameEngineNoUltra = list.single { it.providerId == "other-fast" }
        val crossEngine = list.single { it.providerId == "anthropic" }
        val shared = list.single { it.providerId == "share-p" }
        val badShared = list.single { it.providerId == "share:missing-meta" }

        // Same-engine candidate that actually inherits ultrafast reports ULTRAFAST (matching select()).
        assertEquals(FavoriteFast.ULTRAFAST, current.favoriteFast)
        assertEquals(FavoriteFast.ULTRAFAST, sameEngineUltra.favoriteFast)
        // Model lacking supportsUltrafastMode clamps ultrafast to false -> null.
        assertNull(sameEngineNoUltra.favoriteFast)
        // Cross-engine candidate does NOT inherit codex's active speed -> null.
        assertNull(crossEngine.favoriteFast)
        assertEquals(
            """provider-share-favorite:["share-1","mem-1","share-p","global"]""",
            shared.favoriteSource?.wireId
        )
        assertNotNull(badShared.favoriteSource)
        assertNull(badShared.favoriteSource?.wireId)

        // Changing favoriteSource between list() and select() rejects write without touching routing RPCs.
        currentShareRegion = "cn"
        val error = runCatching { modelOptions.select(task, shared, "high") }.exceptionOrNull()
        assertTrue(error is ModelIssue)
        assertTrue(writes.isEmpty())

        // With session fastMode=false, supporting fastMode alone never sets favoriteFast.
        currentShareRegion = "global"
        sessionFast = false
        val stdList = modelOptions.list(task)
        assertNull(stdList.single { it.providerId == "openai" }.favoriteFast)
        assertNull(stdList.single { it.providerId == "other-ultra" }.favoriteFast)

        // Staged switch on claude-code with fastMode=true exposes FAST on that engine only.
        pendingIntent = JSONObject()
            .put("targetAgentKind", "claude-code")
            .put("providerId", "anthropic")
            .put("model", "c1")
            .put("effort", "high")
            .put("fastMode", true)
        val stagedList = modelOptions.list(task)
        assertNull(stagedList.single { it.providerId == "openai" }.favoriteFast)
        assertEquals(FavoriteFast.FAST, stagedList.single { it.providerId == "anthropic" }.favoriteFast)
        assertTrue(stagedList.single { it.providerId == "anthropic" }.pending)
        assertEquals(
            """provider-share-favorite:["share-1","mem-1","share-p","global"]""",
            catalogFavoriteSource("share-p", shareProvider)?.wireId
        )
    }

    @Test fun buddyModelRoutePreservesUltrafastOnEffortChangeResetsOnSwitchAndBlocksSourceChange() = runTest {
        val pc = Computer("pc-1", "Studio", "macos", true, true, false)
        val target = BuddyModelTarget("pc-1", "bot-1")
        var storedChain = JSONArray()
            .put(
                JSONObject()
                    .put("harness", "codex")
                    .put("model", "m1")
                    .put("providerId", "share-p")
                    .put("effort", "high")
                    .put("fastMode", "ultrafast")
            )
            .put(
                JSONObject()
                    .put("harness", "codex")
                    .put("model", "backup")
                    .put("providerId", "openai")
                    .put("effort", "low")
                    .put("fastMode", false)
            )
            .toString()
        var shareRegion = "global"
        var writes = 0
        var lastWrittenChain: JSONArray? = null

        fun resource(): JSONObject = JSONObject()
            .put("ref", JSONObject().put("collectionId", "teammates").put("kind", "bot").put("id", "bot-1"))
            .put("revision", "rev-1")
            .put(
                "actions", JSONArray().put(
                    JSONObject().put("id", "save").put("disabled", false).put(
                        "fields", JSONArray()
                            .put(JSONObject().put("id", "followsDefault").put("kind", "toggle"))
                            .put(JSONObject().put("id", "modelChain").put("kind", "multiline"))
                    )
                )
            )
            .put(
                "blocks", JSONArray().put(
                    JSONObject().put("id", "models").put("primitive", "form").put(
                        "data", JSONObject()
                            .put("actionId", "save")
                            .put("acceptsModelSelection", true)
                            .put(
                                "values", JSONObject()
                                    .put("followsDefault", false)
                                    .put("modelChain", storedChain)
                            )
                    )
                )
            )

        val rpc = TaskRpc { channel, args ->
            when (channel) {
                "maker:remote-resources:get" -> resource()
                "maker:list-available-agents" -> JSONArray().put("codex")
                "maker:list-plugin-engines" -> JSONArray()
                "maker:provider:list" -> JSONObject().put(
                    "providers", JSONArray()
                        .put(
                            codexProvider(
                                id = "share-p",
                                extra = {
                                    put(
                                        "favoriteSource", JSONObject()
                                            .put("shareId", "share-1")
                                            .put("memberId", "mem-1")
                                            .put("providerId", "share-p")
                                            .put("region", shareRegion)
                                    )
                                }
                            )
                        )
                        .put(codexProvider(id = "openai"))
                )
                "maker:remote-resources:invoke" -> {
                    writes++
                    val input = args.getJSONObject(0).getJSONObject("input")
                    storedChain = input.getString("modelChain")
                    lastWrittenChain = JSONArray(storedChain)
                    JSONObject().put("ok", true).put("collectionId", "teammates").put("actionId", "save")
                }
                else -> error("unexpected $channel")
            }
        }

        val profile = rpc.readBuddyModels(pc, target)
        assertEquals(FavoriteFast.ULTRAFAST, profile.primary?.fast)
        val sameChoice = profile.choices.single { it.providerId == "share-p" }
        val otherChoice = profile.choices.single { it.providerId == "openai" }

        // Changing effort on the same route preserves "ultrafast" verbatim (not downgraded to true).
        val updatedSame = rpc.saveBuddyModel(pc, target, profile, sameChoice, followsDefault = false, effort = "low")
        assertEquals("ultrafast", lastWrittenChain?.getJSONObject(0)?.opt("fastMode"))
        assertEquals(FavoriteFast.ULTRAFAST, updatedSame.primary?.fast)
        assertEquals(1, writes)

        // Switching to a different route resets fastMode to false (fast = null).
        val switched = rpc.saveBuddyModel(pc, target, updatedSame, otherChoice, followsDefault = false, effort = "high")
        assertEquals(false, lastWrittenChain?.getJSONObject(0)?.opt("fastMode"))
        assertNull(switched.primary?.fast)
        assertEquals(2, writes)

        // Changing favoriteSource before save rejects the write without invoking remote-resources:invoke.
        shareRegion = "cn"
        val err = runCatching {
            rpc.saveBuddyModel(pc, target, switched, sameChoice, followsDefault = false, effort = "high")
        }.exceptionOrNull()
        assertTrue(err is BuddyModelIssue)
        assertEquals(2, writes)
    }

    @Test fun newTaskBuddyTeamAndPluginCatalogsPreserveFavoriteSourceWithoutRemoteDeviceGuessing() = runTest {
        val shareMeta = JSONObject()
            .put("shareId", "share-1")
            .put("memberId", "mem-1")
            .put("providerId", "share-p")
            .put("region", "cn")
        val shareProvider = codexProvider(
            id = "share-p",
            extra = {
                put("deviceId", "share:d1")
                put("favoriteSource", shareMeta)
            },
            modelExtra = {
                put("supportsFastMode", true)
                put("supportsUltrafastMode", true)
            }
        )
        val localProvider = codexProvider(
            id = "openai",
            modelExtra = { put("supportsFastMode", true) }
        )
        val badProvider = codexProvider(id = "share:invalid", extra = {})
        val localPlugin = pluginEngine("acp-plugin:demo:engine")
        val remotePlugin = pluginEngine("acp-plugin:demo:remote", extra = { put("deviceId", "other-pc") })

        val rpc = TaskRpc { channel, _ ->
            when (channel) {
                "maker:list-available-agents" -> JSONArray().put("codex")
                "maker:get-capabilities" -> JSONObject()
                    .put("agentKind", "codex")
                    .put("supportsOrcaWorkerPermissionMode", true)
                    .put("hasFastMode", true)
                "maker:provider:list" -> JSONObject()
                    .put("providers", JSONArray().put(localProvider).put(shareProvider).put(badProvider))
                "maker:list-plugin-engines" -> JSONArray().put(localPlugin).put(remotePlugin)
                "maker:get-new-maker-defaults" -> JSONObject()
                else -> error("unexpected $channel")
            }
        }

        // Plugin enumeration keeps local plugins and still filters out remote deviceId engines.
        val plugins = pluginOptions(JSONArray().put(localPlugin).put(remotePlugin), task = null, mode = null, allowSwitch = true)
        assertEquals(listOf("acp-plugin:demo:engine"), plugins.map { it.providerId })
        assertNull(plugins.single().favoriteSource)
        assertNull(plugins.single().favoriteFast)

        val expectedShareWire = """provider-share-favorite:["share-1","mem-1","share-p","cn"]"""
        // NewTaskOptions preserves source and never pre-enables favoriteFast.
        val newTask = readNewTaskOptions(rpc, "codex", "ask")
        assertEquals(expectedShareWire, newTask.single { it.model.providerId == "share-p" }.model.favoriteSource?.wireId)
        assertNull(newTask.single { it.model.providerId == "share-p" }.model.favoriteFast)
        assertNotNull(newTask.single { it.model.providerId == "share:invalid" }.model.favoriteSource)
        assertNull(newTask.single { it.model.providerId == "share:invalid" }.model.favoriteSource?.wireId)

        // BuddyModels preserves source for builtins and local plugins.
        val buddyChoices = rpc.readBuddyModelChoices()
        assertEquals(expectedShareWire, buddyChoices.single { it.providerId == "share-p" }.favoriteSource?.wireId)
        assertNull(buddyChoices.single { it.providerId == "share-p" }.favoriteFast)
        assertNull(buddyChoices.single { it.plugin }.favoriteSource)

        // TeamOptions does NOT treat the selected execution computer itself as a remote FavoriteSource.
        val teamChoices = readTeamModelsForDevice(rpc, "pc-2")
        val teamLocal = teamChoices.single { it.providerId == "openai" }
        assertNull(teamLocal.favoriteSource)
        assertNull(teamLocal.favoriteFast)
        assertEquals(expectedShareWire, teamChoices.single { it.providerId == "share-p" }.favoriteSource?.wireId)
        assertNull(teamChoices.single { it.agent == "acp" }.favoriteSource)
    }
}
