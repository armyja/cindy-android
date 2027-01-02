package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.BuddyModelChoice
import dev.armyja.cindylite.tasks.ModelOption
import dev.armyja.cindylite.tasks.ProviderIconInfo
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuddyChainEditorTest : LocalizedTest() {
    private fun choice(
        harness: String = "codex",
        model: String = "model-a",
        providerId: String = "provider-a",
        agent: String = if (harness == "claude") "claude-code" else harness,
        efforts: List<String> = listOf("low", "high")
    ) = BuddyModelChoice(
        harness = harness,
        agent = agent,
        model = model,
        label = model,
        providerId = providerId,
        providerName = providerId,
        efforts = efforts,
        defaultEffort = efforts.firstOrNull().orEmpty(),
        plugin = harness == "acp",
        providerIcon = ProviderIconInfo(null, null, 10)
    )

    private fun route(
        harness: String = "codex",
        model: String = "model-a",
        provider: String? = "provider-a",
        effort: Any? = "high",
        fast: Any? = false,
        extra: JSONObject.() -> Unit = {}
    ) = JSONObject().apply {
        put("harness", harness)
        put("model", model)
        if (provider == null) put("providerId", JSONObject.NULL) else put("providerId", provider)
        if (effort != null) put("effort", effort)
        if (fast != null) put("fastMode", fast)
        extra()
    }

    @Test fun validChainEnforcesShapeRoleLimitsAndProtocolTypes() {
        val one = JSONArray().put(route()).toString()
        assertTrue(validBuddyChain(one, creating = true))
        assertTrue(validBuddyChain(one, creating = false))
        assertFalse(validBuddyChain("", creating = false))
        assertFalse(validBuddyChain("[]", creating = false))
        assertFalse(validBuddyChain("not-json", creating = false))
        assertFalse(validBuddyChain("{}", creating = false))
        assertFalse(validBuddyChain("[]", creating = true))

        val two = JSONArray().put(route()).put(route(model = "model-b")).toString()
        assertTrue(validBuddyChain(two, creating = false))
        assertFalse(validBuddyChain(two, creating = true))

        val five = JSONArray().also { array ->
            repeat(5) { index -> array.put(route(model = "model-$index")) }
        }.toString()
        assertTrue(validBuddyChain(five, creating = false))
        val six = JSONArray().also { array ->
            repeat(6) { index -> array.put(route(model = "model-$index")) }
        }.toString()
        assertFalse(validBuddyChain(six, creating = false))

        for (bad in listOf(
            route(harness = "shell"),
            route(model = " "),
            route().apply { remove("providerId") },
            route().apply { remove("effort") },
            route().apply { remove("fastMode") },
            route().apply { put("providerId", 7) },
            route().apply { put("effort", 7) },
            route().apply { put("fastMode", "fast") }
        )) {
            assertFalse(bad.toString(), validBuddyChain(JSONArray().put(bad).toString(), creating = false))
        }
        assertTrue(validBuddyChain(JSONArray().put(route(fast = "ultrafast")).toString(), creating = false))
        assertTrue(validBuddyChain(JSONArray().put(route(provider = null)).toString(), creating = false))

        val huge = JSONArray().put(route { put("unknown", "x".repeat(BUDDY_CHAIN_CREATE_MAX_JSON_CHARS)) }).toString()
        assertFalse(validBuddyChain(huge, creating = true))
        assertTrue(validBuddyChain(huge, creating = false))
    }

    @Test fun routeEditsPreserveUnknownFieldsAndDoNotDropOtherSlots() {
        val original = JSONArray(listOf(
            route {
                put("modelGroup", "group-fixture")
                put("agentDeviceId", "remote-device-fixture")
                put("future", JSONObject().put("nested", true))
            },
            route(model = "fallback-test", fast = "ultrafast") {
                put("unknownSlot", "keep-me")
            }
        )).toString()
        val routes = requireNotNull(buddyChainRoutes(original))
        assertEquals(2, routes.size)
        assertEquals("group-fixture", routes[0].raw.getString("modelGroup"))
        assertEquals(true, routes[0].raw.getJSONObject("future").getBoolean("nested"))
        assertEquals("ultrafast", routes[1].fastMode)

        val replaced = requireNotNull(updateBuddyChainRoute(
            original, 0, choice(harness = "acp", model = "gemini-test", providerId = "acp-plugin:test:gemini", agent = "acp"), "low"
        ))
        val replacedArray = JSONArray(replaced)
        val first = replacedArray.getJSONObject(0)
        assertEquals("acp", first.getString("harness"))
        assertEquals("gemini-test", first.getString("model"))
        assertEquals("acp-plugin:test:gemini", first.getString("providerId"))
        assertEquals("low", first.getString("effort"))
        assertEquals(false, first.getBoolean("fastMode"))
        assertEquals("group-fixture", first.getString("modelGroup"))
        assertEquals("remote-device-fixture", first.getString("agentDeviceId"))
        assertEquals(true, first.getJSONObject("future").getBoolean("nested"))
        assertEquals("fallback-test", replacedArray.getJSONObject(1).getString("model"))
        assertEquals("keep-me", replacedArray.getJSONObject(1).getString("unknownSlot"))

        val effortOnly = requireNotNull(updateBuddyChainRoute(
            original, 1, choice(model = "fallback-test"), "high"
        ))
        val second = JSONArray(effortOnly).getJSONObject(1)
        assertEquals("high", second.getString("effort"))
        assertEquals("ultrafast", second.getString("fastMode"))
        assertEquals("keep-me", second.getString("unknownSlot"))

        val appended = requireNotNull(appendBuddyChainRoute(
            replaced, choice(harness = "claude", model = "claude-test", providerId = "anthropic-test"), "high"
        ))
        val appendedArray = JSONArray(appended)
        assertEquals(3, appendedArray.length())
        assertEquals("group-fixture", appendedArray.getJSONObject(0).getString("modelGroup"))
        assertEquals("claude-test", appendedArray.getJSONObject(2).getString("model"))
        assertNull(appendBuddyChainRoute(replaced, choice(model = "third"), "high", creating = true))

        val removed = requireNotNull(removeBuddyChainRoute(appended, 1))
        val removedArray = JSONArray(removed)
        assertEquals(2, removedArray.length())
        assertEquals("gemini-test", removedArray.getJSONObject(0).getString("model"))
        assertEquals("claude-test", removedArray.getJSONObject(1).getString("model"))
        assertNull(removeBuddyChainRoute(appended, 99))
        assertNull(updateBuddyChainRoute("not-json", 0, choice(), "low"))
    }

    @Test fun chainNeverAcceptsInvalidEditsOrExceedsFiveSlots() {
        var chain = JSONArray().put(route(model = "model-0")).toString()
        chain = requireNotNull(appendBuddyChainRoute(chain, choice(model = "model-1"), "high"))
        chain = requireNotNull(appendBuddyChainRoute(chain, choice(model = "model-2"), "high"))
        chain = requireNotNull(appendBuddyChainRoute(chain, choice(model = "model-3"), "high"))
        chain = requireNotNull(appendBuddyChainRoute(chain, choice(model = "model-4"), "high"))
        assertEquals(5, JSONArray(chain).length())
        assertNull(appendBuddyChainRoute(chain, choice(model = "model-5"), "high"))
        assertNull(updateBuddyChainRoute(chain, 0, choice(), "not-an-effort"))
        assertNull(updateBuddyChainRoute(chain, 9, choice(), "high"))
        assertTrue(validBuddyChain(chain, creating = false))
        assertFalse(validBuddyChain(chain, creating = true))
    }

    @Test fun choiceSearchMatchesNameProviderModelAndEngine() {
        val option = ModelOption(
            model = "gemini-test", label = "Gemini Partner", efforts = listOf("high"),
            defaultEffort = "high", providerId = "acp-plugin:test:gemini",
            providerName = "Google Gemini", current = false, agent = "acp"
        )
        assertTrue(buddyChainOptionMatches(option, ""))
        assertTrue(buddyChainOptionMatches(option, "gemini partner"))
        assertTrue(buddyChainOptionMatches(option, "GOOGLE"))
        assertTrue(buddyChainOptionMatches(option, "gemini-test"))
        assertTrue(buddyChainOptionMatches(option, "acp-plugin"))
        assertFalse(buddyChainOptionMatches(option, "codex"))
    }

    @Test fun togglingDefaultPreservesEditedCustomDraftWhenTurnedOffAgain() {
        val defaultRaw = JSONArray().put(route(model = "default-model")).toString()
        val editedRaw = JSONArray()
            .put(route(model = "custom-primary") { put("unknownPrimary", "keep") })
            .put(route(model = "custom-backup"))
            .toString()
        var state = BuddyChainToggleState().observe(true, defaultRaw)
        val (customChain, customState) = state.switchTo(false, defaultRaw)
        assertEquals(defaultRaw, customChain)
        state = customState.observe(false, editedRaw)
        val (backToDefault, defaultState) = state.switchTo(true, editedRaw)
        assertEquals(defaultRaw, backToDefault)
        state = defaultState.observe(true, backToDefault)
        val (restoredCustom, restoredState) = state.switchTo(false, backToDefault)
        assertEquals(editedRaw, restoredCustom)
        assertEquals(editedRaw, restoredState.customChain)
        assertEquals(defaultRaw, restoredState.defaultChain)
        assertTrue(validBuddyChain(restoredCustom, creating = false))
        val restored = JSONArray(restoredCustom)
        assertEquals("keep", restored.getJSONObject(0).getString("unknownPrimary"))
        assertEquals("custom-backup", restored.getJSONObject(1).getString("model"))
    }

    @Test fun creatingCanStartFromAnEmptyChainButOnlyOneModel() {
        val one = requireNotNull(appendBuddyChainRoute("[]", choice(model = "created-model"), "low", creating = true))
        assertTrue(validBuddyChain(one, creating = true))
        assertEquals("created-model", JSONArray(one).getJSONObject(0).getString("model"))
        assertNull(appendBuddyChainRoute(one, choice(model = "second-model"), "low", creating = true))
    }

    @Test fun appendRejectsUnsupportedShapeInsteadOfDroppingExistingChain() {
        for (bad in listOf("", "not-json", "{}", "[{\"harness\":\"unknown\",\"model\":\"m\"}]")) {
            assertNull("bad chain: $bad", appendBuddyChainRoute(bad, choice(), "low"))
        }
        val chain = JSONArray().put(route()).toString()
        assertNull(appendBuddyChainRoute(chain, choice(efforts = emptyList()), "high"))
    }
}
