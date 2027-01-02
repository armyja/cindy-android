package dev.armyja.cindylite.tasks

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelFavoriteSourceTest {

    private fun opt(
        providerId: String,
        model: String = "m1",
        agent: String = "codex",
        efforts: List<String> = listOf("low", "high"),
        source: FavoriteSource? = null,
        fast: FavoriteFast? = null
    ) = ModelOption(
        model = model,
        label = model,
        efforts = efforts,
        defaultEffort = efforts.firstOrNull().orEmpty(),
        providerId = providerId,
        providerName = providerId,
        current = false,
        agent = agent,
        favoriteSource = source,
        favoriteFast = fast
    )

    @Test fun encodesValidSourcesWithoutSlashEscapingAndRedactsToString() {
        assertNull(catalogFavoriteSource("opencode-go", JSONObject().put("id", "opencode-go")))
        // Standalone owner metadata must not disable a normal local provider.
        assertNull(catalogFavoriteSource("opencode-go", JSONObject().put("id", "opencode-go").put("owner", JSONObject())))

        val deviceSource = catalogFavoriteSource(
            "openai/v1",
            JSONObject().put("id", "openai/v1").put("deviceId", "dev/01")
        )
        assertEquals("""agent-device-favorite:["dev/01","openai/v1"]""", deviceSource?.wireId)
        assertFalse(deviceSource.toString().contains("dev/01"))

        val shareMeta = JSONObject()
            .put("id", "openai")
            .put("deviceId", "share:s1")
            .put("favoriteSource", JSONObject()
                .put("providerId", "openai")
                .put("shareId", "share/1")
                .put("memberId", "mem/2")
                .put("owner", JSONObject().put("region", "cn")))
        val shareSource = catalogFavoriteSource("openai", shareMeta)
        assertEquals("""provider-share-favorite:["share/1","mem/2","openai","cn"]""", shareSource?.wireId)
        assertFalse(shareSource.toString().contains("share/1"))

        assertNull(catalogFavoriteSource("acp-plugin:docs:main", JSONObject().put("providerId", "acp-plugin:docs:main")))
        assertEquals("cc", opt("acp-plugin:docs:main", agent = "acp").favoriteConfig("high")?.agent)

        val remotePluginSource = catalogFavoriteSource(
            "acp-plugin:docs:main@laptop-1",
            JSONObject().put("providerId", "acp-plugin:docs:main").put("agentDeviceId", "laptop-1")
        )
        assertEquals("""agent-device-favorite:["laptop-1","acp-plugin:docs:main"]""", remotePluginSource?.wireId)
        assertEquals("cc", opt("acp-plugin:docs:main@laptop-1", agent = "acp", source = remotePluginSource).favoriteConfig("high")?.agent)

        val groupSource = catalogFavoriteSource(
            MODEL_GROUP_FAVORITE_PROVIDER_ID,
            JSONObject().put("favoriteSource", MODEL_GROUP_FAVORITE_PROVIDER_ID)
        )
        assertEquals(MODEL_GROUP_FAVORITE_PROVIDER_ID, groupSource?.wireId)
        val groupConfig = requireNotNull(
            opt(MODEL_GROUP_FAVORITE_PROVIDER_ID, agent = "codex", source = groupSource, fast = FavoriteFast.FAST)
                .favoriteConfig("high")
        )
        assertEquals(FavoriteConfig(MODEL_GROUP_FAVORITE_PROVIDER_ID, "m1", "cc", null, null), groupConfig)

        // Redacted toString on config, saved model, and change.
        assertFalse(groupConfig.toString().contains("m1"))
        val saved = SavedModel("secret-uid", groupConfig)
        assertFalse(saved.toString().contains("secret-uid"))
        assertFalse(FavoriteChange(groupConfig, saved).toString().contains("secret-uid"))
    }

    @Test fun rejectsShareDeviceMisuseAmbiguityConflictsWrongTypesAndModelGroupMisrouting() {
        val share = JSONObject("""{"providerId":"openai","shareId":"s","memberId":"m","region":"cn"}""")
        val cases = listOf(
            "share:opaque" to JSONObject(),
            "https://example.invalid/key" to JSONObject(),
            "openai" to JSONObject().put("deviceId", " "),
            "openai" to JSONObject().put("favoriteSource", JSONObject(share.toString()).put("kind", "device")),
            "openai" to JSONObject().put("favoriteSource", JSONObject(share.toString()).put("kind", "unknown")),
            "openai" to JSONObject().put("favoriteSource", JSONObject(share.toString()).put("deviceId", "d")),
            "openai" to JSONObject().put("favoriteSource", JSONObject(share.toString()).apply { remove("providerId") }),
            "openai" to JSONObject(share.toString()).put("deviceId", "d"),
            // share: deviceId without favoriteSource must never become agent-device-favorite.
            "openai" to JSONObject().put("deviceId", "share:missing"),
            "openai" to JSONObject().put("agentDeviceId", "share:missing"),
            """agent-device-favorite:["share:missing","openai"]""" to JSONObject(),
            // Bare @host plugin and mismatched @host.
            "acp-plugin:docs:main@host" to JSONObject(),
            "acp-plugin:docs:main@hostA" to JSONObject().put("deviceId", "hostB").put("providerId", "acp-plugin:docs:main"),
            // Wildcard, control chars, and arbitrary alias fields must not guess a source.
            "*" to JSONObject(),
            "bad\nid" to JSONObject(),
            "openai" to JSONObject().put("id", "other"),
            "openai" to JSONObject().put("providerId", "other"),
            // Normal provider must never be misrouted to model-group-favorite:.
            "openai" to JSONObject().put("favoriteSource", MODEL_GROUP_FAVORITE_PROVIDER_ID),
            "openai" to JSONObject().put("favoriteSource", JSONObject().put("kind", "model-group")),
            "model-group-favorite:extra" to JSONObject(),
            // Conflicts between explicit favoriteSource and metadata device/share/member/region/inner.
            "openai" to JSONObject()
                .put("favoriteSource", """agent-device-favorite:["d1","openai"]""")
                .put("deviceId", "d2"),
            "openai" to JSONObject()
                .put("favoriteSource", """provider-share-favorite:["s1","m1","openai","cn"]""")
                .put("shareId", "s2"),
            "openai" to JSONObject()
                .put("favoriteSource", """provider-share-favorite:["s1","m1","openai","cn"]""")
                .put("memberId", "m2"),
            "openai" to JSONObject()
                .put("favoriteSource", """provider-share-favorite:["s1","m1","openai","cn"]""")
                .put("owner", JSONObject().put("region", "global")),
            "openai" to JSONObject()
                .put("favoriteSource", """provider-share-favorite:["s1","m1","other","cn"]"""),
            // Wrong metadata types must fail closed rather than silently falling back to local.
            "openai" to JSONObject().put("deviceId", 123),
            "openai" to JSONObject().put("owner", "not-an-object"),
            "openai" to JSONObject().put("shareId", 99),
            "openai" to JSONObject().put("region", true),
            // Nested sources, non-canonical JSON, bad region, and oversized wire.
            """agent-device-favorite:["d","provider-share-favorite:[\"s\",\"m\",\"o\",\"cn\"]"]""" to JSONObject(),
            """agent-device-favorite:["d\/1","openai"]""" to JSONObject(),
            """agent-device-favorite:['d1','openai']""" to JSONObject(),
            "openai" to JSONObject().put("shareId", "s1").put("memberId", "m1").put("owner", JSONObject().put("region", "eu")),
            "openai" to JSONObject().put("deviceId", "d".repeat(520))
        )
        for ((providerId, meta) in cases) {
            val result = catalogFavoriteSource(providerId, meta)
            assertNotNull("Expected invalid source marker for $providerId ($meta)", result)
            assertNull("Expected wireId=null for $providerId ($meta)", result?.wireId)
            assertNull(opt(providerId, source = result).favoriteConfig("high"))
        }
    }

    @Test fun roundTripsFullSnapshotsForSharePluginGroupFastAndRejectsStrictTypeErrors() = runBlocking {
        val sent = mutableListOf<JSONObject>()
        var stored = JSONArray()
        var nextUid = 1
        val rpc = TaskRpc { channel, args ->
            if (channel == "maker:model-favorites:apply") {
                val req = args.getJSONObject(0)
                sent.add(req)
                when (req.getString("kind")) {
                    "add" -> {
                        val item = JSONObject(req.getJSONObject("item").toString()).put("uid", "u-${nextUid++}")
                        stored.put(item)
                    }
                    "remove" -> {
                        val expected = req.getJSONObject("expected")
                        val next = JSONArray()
                        for (i in 0 until stored.length()) {
                            val row = stored.getJSONObject(i)
                            if (row.getString("uid") != expected.getString("uid")) next.put(row)
                        }
                        stored = next
                    }
                }
            }
            stored
        }

        val shareSource = catalogFavoriteSource(
            "openai",
            JSONObject()
                .put("deviceId", "share:s1")
                .put("favoriteSource", JSONObject()
                    .put("providerId", "openai")
                    .put("shareId", "s1")
                    .put("memberId", "m1")
                    .put("owner", JSONObject().put("region", "cn")))
        )
        val pluginSource = catalogFavoriteSource(
            "acp-plugin:docs:main",
            JSONObject().put("providerId", "acp-plugin:docs:main").put("deviceId", "pc-1")
        )
        val shareCfg = requireNotNull(opt("openai", source = shareSource).favoriteConfig("high"))
        val pluginCfg = requireNotNull(opt("acp-plugin:docs:main", agent = "acp", source = pluginSource).favoriteConfig("low"))
        val groupCfg = requireNotNull(opt(MODEL_GROUP_FAVORITE_PROVIDER_ID, agent = "codex").favoriteConfig(""))
        val fastCfg = FavoriteConfig("openai", "m1", "codex", "high", FavoriteFast.FAST)
        val ultraCfg = fastCfg.copy(fast = FavoriteFast.ULTRAFAST)

        // Default includeFast=false forbids fast/ultrafast writes.
        assertTrue(runCatching { rpc.modelFavorites(FavoriteChange(fastCfg)) }.isFailure)
        assertTrue(runCatching { rpc.modelFavorites(FavoriteChange(ultraCfg)) }.isFailure)
        assertTrue(sent.isEmpty())

        // Add full mixed snapshot with includeFast=true.
        val s1 = rpc.modelFavorites(FavoriteChange(shareCfg), includeFast = true).single { it.config == shareCfg }
        val s2 = rpc.modelFavorites(FavoriteChange(pluginCfg), includeFast = true).single { it.config == pluginCfg }
        val s3 = rpc.modelFavorites(FavoriteChange(groupCfg), includeFast = true).single { it.config == groupCfg }
        val s4 = rpc.modelFavorites(FavoriteChange(fastCfg), includeFast = true).single { it.config == fastCfg }
        val s5 = rpc.modelFavorites(FavoriteChange(ultraCfg), includeFast = true).single { it.config == ultraCfg }
        assertEquals(5, rpc.modelFavorites(null, includeFast = true).size)
        // Default read omits only paid fast entries, retaining share/plugin/group.
        assertEquals(setOf(s1.uid, s2.uid, s3.uid), rpc.modelFavorites(null).map { it.uid }.toSet())

        // Remove exact rows one by one verifying fast wire markers.
        assertEquals(listOf(s1, s2, s3, s4), rpc.modelFavorites(FavoriteChange(ultraCfg, s5), includeFast = true))
        assertEquals("ultrafast", sent.last().getJSONObject("expected").get("fast"))
        assertEquals(listOf(s1, s2, s3), rpc.modelFavorites(FavoriteChange(fastCfg, s4), includeFast = true))
        assertEquals(true, sent.last().getJSONObject("expected").get("fast"))
        assertEquals(listOf(s1, s2), rpc.modelFavorites(FavoriteChange(groupCfg, s3), includeFast = true))
        assertEquals(listOf(s1), rpc.modelFavorites(FavoriteChange(pluginCfg, s2), includeFast = true))
        assertTrue(rpc.modelFavorites(FavoriteChange(shareCfg, s1), includeFast = true).isEmpty())

        // Explicit null fast/effort and unknown fast must be skipped, never treated as standard.
        val badRows = JSONArray()
            .put(JSONObject("""{"uid":"n1","providerId":"openai","modelId":"m1","agent":"codex","fast":null}"""))
            .put(JSONObject("""{"uid":"n2","providerId":"openai","modelId":"m1","agent":"codex","effort":null}"""))
            .put(JSONObject("""{"uid":"n3","providerId":"openai","modelId":"m1","agent":"codex","fast":"turbo"}"""))
            .put(JSONObject("""{"uid":"ok","providerId":"openai","modelId":"m1","agent":"codex"}"""))
        val badRpc = TaskRpc { _, _ -> badRows }
        assertEquals(listOf("ok"), badRpc.modelFavorites(null, includeFast = true).map { it.uid })
        val removal = FavoriteChange(fastCfg, SavedModel("n3", fastCfg))
        assertTrue(runCatching { badRpc.modelFavorites(removal, includeFast = true) }.isFailure)

        // Mismatched fast receipt must fail.
        val wrongReceiptRpc = TaskRpc { _, _ ->
            JSONArray().put(JSONObject("""{"uid":"u-std","providerId":"openai","modelId":"m1","agent":"codex","effort":"high"}"""))
        }
        assertTrue(runCatching { wrongReceiptRpc.modelFavorites(FavoriteChange(fastCfg), includeFast = true) }.isFailure)
    }
}
