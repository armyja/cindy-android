package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.catalogue
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BuddyResourcesTest : LocalizedTest() {
    private class Fake {
        val calls = mutableListOf<Pair<String, String>>()
        var get: (JSONObject) -> Any? = { error("unexpected get") }
        var invoke: (JSONObject) -> Any? = { error("unexpected invoke") }

        val rpc = TaskRpc { channel, args ->
            calls += channel to args.toString()
            when (channel) {
                "maker:remote-resources:get" -> get(args.getJSONObject(0))
                "maker:remote-resources:invoke" -> invoke(args.getJSONObject(0))
                else -> error("Unexpected RPC $channel")
            }
        }

        fun requests(channel: String): List<JSONObject> = calls
            .filter { it.first == channel }
            .map { JSONArray(it.second).getJSONObject(0) }
    }

    private fun localized(fallback: String, en: String? = null, zh: String? = null): JSONObject {
        val translations = JSONObject()
        if (en != null) translations.put("en", en)
        if (zh != null) translations.put("zh-CN", zh)
        return JSONObject().put("fallback", fallback).put("translations", translations)
    }

    private fun ref(id: String) = JSONObject()
        .put("collectionId", "teammates").put("kind", "bot").put("id", id)

    private fun response(id: String, title: Any = "Buddy", blocks: JSONArray = JSONArray(),
                         actions: JSONArray = JSONArray(), revision: String = "rev-1") =
        JSONObject()
            .put("ref", ref(id))
            .put("revision", revision)
            .put("display", JSONObject().put("title", title))
            .put("blocks", blocks)
            .put("actions", actions)

    private fun field(id: String, label: Any = id, kind: String = "text", required: Boolean = false,
                      options: JSONArray? = null) = JSONObject()
        .put("id", id).put("label", label).put("kind", kind).put("required", required).apply {
            if (options != null) put("options", options)
        }

    private fun action(id: String, label: Any = "Save", fields: JSONArray = JSONArray(),
                       disabled: Boolean = false, tone: String? = null, confirmation: JSONObject? = null) =
        JSONObject().put("id", id).put("label", label).put("disabled", disabled).apply {
            if (fields.length() > 0 || id.isNotEmpty()) put("fields", fields)
            if (tone != null) put("tone", tone)
            if (confirmation != null) put("confirmation", confirmation)
        }

    private fun formBlock(id: String, primitive: String = "form", actionId: String? = "a1",
                          values: JSONObject? = null, title: Any? = null,
                          text: String = "form text", extra: JSONObject = JSONObject()): JSONObject {
        val data = JSONObject()
        if (actionId != null) data.put("actionId", actionId)
        if (values != null) data.put("values", values)
        for (key in extra.keys()) data.put(key, extra.opt(key))
        return JSONObject().put("id", id).put("primitive", primitive).put("fallbackMarkdown", text).apply {
            if (title != null) put("title", title)
            put("data", data)
        }
    }

    private fun creationPage(actionId: String = "bound-create-id"): JSONObject {
        val actions = JSONArray().put(action("bound-create-id", localized("New Buddy", "New Buddy", "创建伙伴"), JSONArray()
            .put(field("name", localized("Name", "Name", "名字"), "text", true))
            .put(field("avatarImageBase64", localized("Avatar", "Avatar", "头像"), "text", true))))
        val chain = JSONArray().put(JSONObject().put("harness", "codex").put("model", "m-1")
            .put("providerId", "openai").put("effort", "high").put("fastMode", false)).toString()
        val block = formBlock("create", actionId = if (actionId == "bound-create-id") "bound-create-id" else "missing",
            values = JSONObject().put("name", "").put("avatarImageBase64", ""),
            title = localized("New Buddy", "New Buddy", "创建伙伴"), text = "Create",
            extra = JSONObject().put("creationModelChain", chain))
        return response("create", localized("New Buddy", "New Buddy", "创建伙伴"), JSONArray().put(block), actions)
    }

    private fun profilePage(actionId: String = "bound-profile-id", disabled: Boolean = false,
                            withEntries: Boolean = true, extraBlock: JSONObject? = null): JSONObject {
        val actions = JSONArray().put(action(actionId, localized("Save", "Save", "保存"), JSONArray()
            .put(field("name", localized("Name", "Name", "名字"), "text", true))
            .put(field("description", localized("About", "About", "简介"), "multiline"))
            .put(field("enabled", localized("Enabled", "Enabled", "启用"), "toggle"))
            .put(field("permission", localized("Permission", "Permission", "权限"), "select", options = JSONArray()
                .put(JSONObject().put("value", "ask").put("label", localized("Ask", "Ask", "询问")))
                .put(JSONObject().put("value", "auto").put("label", localized("Auto", "Auto", "自动"))))),
            disabled = disabled,
            confirmation = JSONObject().put("title", localized("Save changes", "Save changes", "保存更改"))
                .put("body", localized("Apply these settings?", "Apply these settings?", "应用这些设置？"))
                .put("confirmLabel", localized("Save", "Save", "保存"))))
            .put(action("bound-delete-id", localized("Delete Buddy", "Delete Buddy", "删除伙伴"), JSONArray()
                .put(field("keepLocalProject", localized("Keep local folder", "Keep local folder", "保留本地目录"), "toggle")),
                tone = "destructive",
                confirmation = JSONObject().put("title", localized("Delete Buddy", "Delete Buddy", "删除伙伴"))))
        val profileValues = JSONObject().put("name", "小安").put("description", "Helpful")
            .put("enabled", true).put("permission", "ask").put("admin", "injected")
        val entries = JSONArray().put(JSONObject().put("id", "memory")
            .put("title", localized("Saved memories", "Saved memories", "已存记忆"))
            .put("subtitle", localized("3 items", "3 items", "3 条"))
            .put("resourceId", "settings:bot_a/memory"))
            .apply {
                put(JSONObject().put("id", "foreign").put("title", "Foreign").put("resourceId", "settings:bot_b/memory"))
                put(JSONObject().put("id", "evil").put("title", "Evil").put("resourceId", "settings:bot_a/unknown"))
                put(JSONObject().put("id", "malformed"))
            }
        val profileData = JSONObject().put("actionId", actionId).put("values", profileValues)
            .put("entries", entries)
            .put("portraits", JSONArray()
                .put(JSONObject().put("value", "a").put("uri", "data:image/png;base64,AAAA"))
                .put(JSONObject().put("value", "b").put("uri", "data:image/jpeg;base64,AAAA"))
                .put(JSONObject().put("value", "c").put("uri", "https://example.invalid/x.png")))
        val profile = JSONObject().put("id", "profile")
            .put("primitive", "form").put("fallbackMarkdown", "Profile intro")
            .put("title", localized("Profile", "Profile", "资料"))
            .put("data", profileData)
        val blocks = JSONArray().put(profile)
        blocks.put(formBlock("bad-form", actionId = "bound-profile-id",
            values = JSONObject().put("name", 42), text = "Bad form"))
        val unknownValues = JSONObject().put("name", "x").put("enabled", true)
        blocks.put(formBlock("unsupported", primitive = "image", actionId = actionId,
            values = unknownValues, text = "Image summary"))
        blocks.put(JSONObject().put("id", "search").put("primitive", "search")
            .put("fallbackMarkdown", "")
            .put("data", JSONObject().put("query", "coffee")
                .put("placeholder", localized("Search memories", "Search memories", "搜索记忆"))))
        if (extraBlock != null) blocks.put(extraBlock)
        return response("bot_a", localized("小安", "Xiao An", "小安"), blocks, actions, "rev-profile")
    }

    private fun profileBlock(page: JSONObject, id: String): JSONObject =
        (0 until page.getJSONArray("blocks").length()).map { page.getJSONArray("blocks").getJSONObject(it) }
            .first { it.optString("id") == id }

    private fun pageWithAction(fake: Fake, response: JSONObject, botId: String, resourceId: String = botId): BuddyPage {
        fake.get = { response }
        return runBlocking { fake.rpc.readBuddyPage(botId, resourceId) }
    }

    private suspend fun expectIssue(code: String, block: suspend () -> Unit): BuddyPageIssue {
        val error = try {
            block()
            fail("Expected BuddyPageIssue $code")
            error("unreachable")
        } catch (error: BuddyPageIssue) {
            error
        }
        assertEquals(code, error.code)
        assertTrue(error.message!!.isNotBlank())
        return error
    }

    private fun successEffects(navigateId: String? = null, toast: Any? = null, collectionId: String = "teammates"): JSONObject {
        val effects = JSONArray().put(JSONObject().put("kind", "refresh-collection").put("collectionId", collectionId))
        if (navigateId != null) effects.put(JSONObject().put("kind", "navigate")
            .put("target", JSONObject().put("kind", "resource").put("ref", ref(navigateId))))
        if (toast != null) effects.put(JSONObject().put("kind", "toast").put("message", toast))
        return JSONObject().put("effects", effects)
    }

    @Test fun creationReadsBoundActionAndAppliesOnceWithRequestIdAndNavigateReceipt() = runBlocking {
        val fake = Fake()
        val response = creationPage()
        fake.get = { response }
        fake.invoke = { request ->
            assertEquals("bound-create-id", request.getString("actionId"))
            assertEquals("create", request.getJSONObject("resourceRef").getString("id"))
            successEffects("bot_new_123", localized("Created", "Created", "已创建"))
        }
        val page = fake.rpc.readBuddyPage("create")
        assertEquals("create", page.id)
        assertEquals("rev-1", page.revision)
        assertEquals("创建伙伴", page.title)
        val panel = page.panels.single()
        assertEquals("create", panel.id)
        assertEquals("bound-create-id", panel.action!!.id)
        assertEquals("创建伙伴", panel.action!!.label)
        assertTrue(panel.creationModelChain!!.contains("codex"))
        assertEquals(listOf("name", "avatarImageBase64"), panel.action!!.fields.map { it.id })
        val get = fake.requests("maker:remote-resources:get").single()
        val client = get.getJSONObject("client")
        assertEquals(1, client.getInt("protocolVersion"))
        assertEquals("zh-CN", client.getString("locale"))
        val primitives = client.getJSONArray("primitives").let { array ->
            (0 until array.length()).map { array.getString(it) }
        }
        assertTrue(primitives.containsAll(listOf("search", "companion-delete-keep-project", "form", "action", "list")))
        assertEquals("create", get.getJSONObject("ref").getString("id"))

        val modelChain = JSONArray().put(JSONObject().put("harness", "codex").put("model", "m-1")
            .put("providerId", "openai").put("effort", "high").put("fastMode", false)).toString()
        val receipt = fake.rpc.applyBuddyPanel("create", page, panel, mapOf(
            "name" to "  Buddy One ", "avatarImageBase64" to "AAAA", "requestId" to "request-1234567890",
            "modelChain" to modelChain
        ))
        assertEquals("bot_new_123", receipt.navigateId)
        assertEquals("已创建", receipt.notice)
        val invoke = fake.requests("maker:remote-resources:invoke").single()
        assertEquals("teammates", invoke.getString("collectionId"))
        assertEquals("bound-create-id", invoke.getString("actionId"))
        assertEquals("create", invoke.getJSONObject("resourceRef").getString("id"))
        val sent = invoke.getJSONObject("input")
        assertEquals("Buddy One", sent.getString("name"))
        assertEquals("AAAA", sent.getString("avatarImageBase64"))
        assertEquals("request-1234567890", sent.getString("requestId"))
        assertEquals(modelChain, sent.getString("modelChain"))
        assertEquals("zh-CN", invoke.getJSONObject("client").getString("locale"))

        // A bound action object is single-use once a call was actually sent.
        expectIssue("PRECONDITION_FAILED") {
            fake.rpc.applyBuddyPanel("create", page, panel, mapOf(
                "name" to "Again", "avatarImageBase64" to "AAAA", "requestId" to "request-1234567890"
            ))
        }
        assertEquals(1, fake.requests("maker:remote-resources:invoke").size)
    }

    @Test fun creationValidationAndNavigateReceiptFailuresAreClassified() = runBlocking {
        val fake = Fake()
        val validInput = mapOf(
            "name" to "Buddy", "avatarImageBase64" to "AAAA", "requestId" to "request-1234567890"
        )
        suspend fun freshPage(): Pair<BuddyPage, BuddyPanel> {
            fake.get = { creationPage() }
            val page = fake.rpc.readBuddyPage("create")
            return page to page.panels.single()
        }
        var (page, panel) = freshPage()
        expectIssue("INVALID_PARAMS") {
            fake.rpc.applyBuddyPanel("create", page, panel, validInput - "requestId")
        }
        expectIssue("INVALID_PARAMS") {
            fake.rpc.applyBuddyPanel("create", page, panel, validInput + ("requestId" to "short"))
        }
        expectIssue("INVALID_PARAMS") {
            fake.rpc.applyBuddyPanel("create", page, panel, validInput + ("modelChain" to "[]"))
        }
        expectIssue("INVALID_PARAMS") {
            fake.rpc.applyBuddyPanel("create", page, panel, validInput + ("modelChain" to "not-json"))
        }
        expectIssue("INVALID_PARAMS") {
            fake.rpc.applyBuddyPanel("create", page, panel, validInput - "avatarImageBase64")
        }
        expectIssue("INVALID_PARAMS") {
            fake.rpc.applyBuddyPanel("create", page, panel, validInput + ("name" to "  "))
        }
        expectIssue("INVALID_PARAMS") {
            fake.rpc.applyBuddyPanel("create", page, panel, validInput + ("extra" to "x"))
        }
        assertTrue(fake.requests("maker:remote-resources:invoke").isEmpty())

        // Each RPC attempt uses a fresh parsed action (old IDs are one-time).
        suspend fun attempt(reply: Any, expectedCode: String) {
            val pair = freshPage()
            fake.invoke = { reply }
            expectIssue(expectedCode) { fake.rpc.applyBuddyPanel("create", pair.first, pair.second, validInput) }
        }
        attempt(JSONObject().put("effects", JSONArray()), "UNCONFIRMED")
        attempt(JSONObject(), "UNCONFIRMED")
        attempt(JSONObject().put("effects", JSONArray().put(JSONObject().put("kind", "navigate")
            .put("target", JSONObject().put("kind", "resource").put("ref", ref("create"))))), "UNCONFIRMED")
        attempt(JSONObject().put("effects", JSONArray().put(JSONObject().put("kind", "navigate")
            .put("target", JSONObject().put("kind", "resource").put("ref", JSONObject()
                .put("collectionId", "companion-import").put("kind", "import").put("id", "sources"))))), "UNCONFIRMED")
        val pair = freshPage()
        fake.invoke = { throw LinkError("ALREADY_EXISTS") }
        expectIssue("ALREADY_EXISTS") { fake.rpc.applyBuddyPanel("create", pair.first, pair.second, validInput) }
        assertEquals(5, fake.requests("maker:remote-resources:invoke").size)
    }

    @Test fun readAcceptsOnlySameBuddyResourcesAndValidQueries() = runBlocking {
        val fake = Fake()
        fake.get = { request ->
            val id = request.getJSONObject("ref").getString("id")
            response(id, "Buddy")
        }
        val validIds = listOf(
            "bot_a",
            "settings:bot_a/memory",
            "settings:bot_a/memory/user_note",
            "settings:bot_a/memory/h1234567890ab",
            "settings:bot_a/skills",
            "settings:bot_a/skills/new",
            "settings:bot_a/skills/learned",
            "settings:bot_a/skills/_core",
            "settings:bot_a/connections",
            "settings:bot_a/connections/mcp",
            "settings:bot_a/connections/skill/${"a".repeat(64)}",
            "settings:bot_a/avatar",
            "settings:bot_a/projects",
            "settings:bot_a/projects/${"b".repeat(64)}",
            "settings:bot_a/automations",
            "settings:bot_a/automations/job-1",
            "todos:bot_a",
            "working:bot_a/thinking"
        )
        for ((index, id) in validIds.withIndex()) {
            val page = fake.rpc.readBuddyPage("bot_a", id)
            assertEquals(id, page.id)
            assertEquals(id, fake.requests("maker:remote-resources:get").last().getJSONObject("ref").getString("id"))
            assertEquals(index + 1, fake.requests("maker:remote-resources:get").size)
        }
        val before = fake.calls.size
        val invalidIds = listOf(
            "settings:bot_b/memory",
            "settings:bot_a/unknown",
            "settings:bot_a/memory/bad/extra",
            "settings:bot_a/avatar/extra",
            "settings:bot_a/connections/other",
            "settings:bot_a/connections/mcp/not-a-hash",
            "settings:bot_a/skills/../bot_b",
            "settings:bot_b",
            "create",
            "todos:bot_b",
            "working:bot_b/thinking",
            "working:bot_a/two/parts",
            "bot_a/extra"
        )
        for (id in invalidIds) {
            expectIssue("INVALID_PARAMS") { fake.rpc.readBuddyPage("bot_a", id) }
        }
        expectIssue("INVALID_PARAMS") { fake.rpc.readBuddyPage("bot_a", "settings:bot_a/memory", "x".repeat(1001)) }
        expectIssue("INVALID_PARAMS") { fake.rpc.readBuddyPage("bot_a", "settings:bot_a/memory", "bad\u0000query") }
        expectIssue("INVALID_PARAMS") { fake.rpc.readBuddyPage("bad id") }
        expectIssue("INVALID_PARAMS") { fake.rpc.readBuddyPage("create", "bot_a") }
        expectIssue("INVALID_PARAMS") { fake.rpc.readBuddyPage("bot_a", "create") }
        assertEquals(before, fake.calls.size)

        fake.rpc.readBuddyPage("bot_a", "settings:bot_a/memory", "  coffee  ")
        val queryRequest = fake.requests("maker:remote-resources:get").last()
        assertEquals("coffee", queryRequest.getString("query"))
        fake.rpc.readBuddyPage("bot_a", "settings:bot_a/memory", "   ")
        assertFalse(fake.requests("maker:remote-resources:get").last().has("query"))
        // Reading does not require or rewrite the locale if the app language is English.
        val old = catalogue
        try {
            catalogue = LocalizedTest.loadLanguage("en", "values-en")
            fake.rpc.readBuddyPage("bot_a")
            assertEquals("en", fake.requests("maker:remote-resources:get").last()
                .getJSONObject("client").getString("locale"))
        } finally {
            catalogue = old
        }
    }

    @Test fun parsingLocalizesAndFiltersUntrustedPanelsFieldsEntriesAndPortraits() = runBlocking {
        val old = catalogue
        try {
            catalogue = LocalizedTest.loadLanguage("en", "values-en")
            val fake = Fake()
            val response = profilePage()
            fake.get = { response }
            val page = fake.rpc.readBuddyPage("bot_a")
            assertEquals("bot_a", page.id)
            assertEquals("Xiao An", page.title)
            assertEquals(4, page.panels.size)
            val profile = page.panels.first { it.id == "profile" }
            assertEquals("Profile", profile.title)
            assertEquals("Profile intro", profile.text)
            val action = profile.action!!
            assertEquals("bound-profile-id", action.id)
            assertEquals("Save", action.label)
            assertEquals("Save changes", action.confirmation!!.title)
            assertEquals("Apply these settings?", action.confirmation!!.body)
            assertEquals("Save", action.confirmation!!.confirmLabel)
            val fields = action.fields.associateBy { it.id }
            assertEquals(setOf("name", "description", "enabled", "permission"), fields.keys)
            assertEquals("Name", fields.getValue("name").label)
            assertTrue(fields.getValue("name").required)
            assertEquals("toggle", fields.getValue("enabled").kind)
            assertEquals(mapOf("ask" to "Ask", "auto" to "Auto"), fields.getValue("permission").options)
            assertEquals("小安", profile.values["name"])
            assertEquals(true, profile.values["enabled"])
            assertEquals("ask", profile.values["permission"])
            assertFalse(profile.values.containsKey("admin"))
            assertEquals(1, profile.entries.size)
            assertEquals("Saved memories", profile.entries.single().title)
            assertEquals("3 items", profile.entries.single().subtitle)
            assertEquals("settings:bot_a/memory", profile.entries.single().resourceId)
            assertEquals(mapOf("a" to "data:image/png;base64,AAAA"), profile.portraits)

            // Invalid form values make only that panel read-only; undeclared action data
            // and unsupported primitives never become writable.
            val badForm = page.panels.first { it.id == "bad-form" }
            assertNull(badForm.action)
            assertTrue(badForm.values.isEmpty())
            val unsupported = page.panels.first { it.id == "unsupported" }
            assertEquals("image", unsupported.primitive)
            assertNull(unsupported.action)
            assertTrue(unsupported.values.isEmpty())
            assertEquals("Image summary", unsupported.text)
            val search = page.panels.first { it.id == "search" }
            assertEquals("search", search.primitive)
            assertEquals("coffee", search.query)
            assertEquals("Search memories", search.placeholder)
            assertNull(search.action)
        } finally {
            catalogue = old
        }
    }

    @Test fun parsingSkipsMalformedDeclarationsAndDuplicateOrForeignEntries() = runBlocking {
        val fake = Fake()
        val actions = JSONArray()
            .put(action("good", "Good", JSONArray().put(field("a", "A", "text")), disabled = false))
            .put(action("duplicate-field", "Bad", JSONArray().put(field("a", "A")).put(field("a", "B"))))
            .put(action("unknown-kind", "Bad", JSONArray().put(field("a", "A", "unknown"))))
            .put(action("bad-select", "Bad", JSONArray().put(field("a", "A", "select"))))
            .put(action("bad-confirm", "Bad", JSONArray().put(field("a", "A")),
                confirmation = JSONObject().put("title", 42)))
        val blocks = JSONArray()
            .put(formBlock("good", actionId = "good", values = JSONObject().put("a", "ok")))
            .put(formBlock("dup", actionId = "duplicate-field", values = JSONObject().put("a", "ok")))
            .put(formBlock("unknown", actionId = "unknown-kind", values = JSONObject().put("a", "ok")))
            .put(formBlock("select", actionId = "bad-select", values = JSONObject().put("a", "ok")))
            .put(formBlock("confirm", actionId = "bad-confirm", values = JSONObject().put("a", "ok")))
            .put(formBlock("missing-action", actionId = "not-declared", values = JSONObject().put("a", "ok")))
            .put(JSONObject().put("id", "missing").put("primitive", "form"))
            .put(formBlock("duplicated", actionId = "good", values = JSONObject().put("a", "ok")))
            .put(JSONObject().put("id", "duplicated").put("primitive", "markdown")
                .put("fallbackMarkdown", "duplicate id"))
        fake.get = { response("bot_a", "Buddy", blocks, actions) }
        val page = fake.rpc.readBuddyPage("bot_a")
        assertEquals(listOf("good", "dup", "unknown", "select", "confirm", "missing-action"), page.panels.map { it.id })
        assertNotNull(page.panels.first().action)
        assertEquals("ok", page.panels.first().values["a"])
        for (panel in page.panels.drop(1)) assertNull(panel.action)
    }

    @Test fun duplicatedOrAmbiguousActionDeclarationsAreNotExecutable() = runBlocking {
        val fake = Fake()
        val actions = JSONArray().put(action("same"))
            .put(action("same", disabled = true))
            .put(action("same"))
            .put(action("broken", fields = JSONArray().put(field("name").put("required", "false"))))
        val blocks = JSONArray().put(formBlock("delete", "action", "same"))
            .put(formBlock("profile", actionId = "broken", values = JSONObject().put("name", "sample")))
        fake.get = { response("bot_a", blocks = blocks, actions = actions) }
        val page = fake.rpc.readBuddyPage("bot_a")
        assertEquals(2, page.panels.size)
        page.panels.forEach { panel ->
            assertNull(panel.action)
            expectIssue("UNSUPPORTED") { fake.rpc.applyBuddyPanel("bot_a", page, panel, emptyMap()) }
        }
        assertTrue(fake.requests("maker:remote-resources:invoke").isEmpty())
    }

    @Test fun multiplePanelsSharingOneGrantCannotRepeatAnUncertainWrite() = runBlocking {
        val fake = Fake()
        val blocks = JSONArray().put(formBlock("first", "action", "shared"))
            .put(formBlock("second", "action", "shared"))
        fake.get = { response("bot_a", blocks = blocks, actions = JSONArray().put(action("shared"))) }
        fake.invoke = { throw java.io.IOException() }
        val page = fake.rpc.readBuddyPage("bot_a")
        expectIssue("UNCONFIRMED") { fake.rpc.applyBuddyPanel("bot_a", page, page.panels.first(), emptyMap()) }
        expectIssue("PRECONDITION_FAILED") { fake.rpc.applyBuddyPanel("bot_a", page, page.panels.last(), emptyMap()) }
        assertEquals(1, fake.requests("maker:remote-resources:invoke").size)
    }

    @Test fun applyValidatesDeclaredFieldsTypesOptionsAndInputSize() = runBlocking {
        val fake = Fake()
        val response = profilePage()
        fake.get = { response }
        fake.invoke = { successEffects(toast = localized("Saved", "Saved", "已保存")) }
        val page = fake.rpc.readBuddyPage("bot_a")
        val panel = page.panels.first { it.id == "profile" }
        val blockCount = fake.calls.size
        expectIssue("INVALID_PARAMS") {
            fake.rpc.applyBuddyPanel("bot_a", page, panel, mapOf("admin" to "x"))
        }
        expectIssue("INVALID_PARAMS") {
            fake.rpc.applyBuddyPanel("bot_a", page, panel, mapOf("enabled" to "true"))
        }
        expectIssue("INVALID_PARAMS") {
            fake.rpc.applyBuddyPanel("bot_a", page, panel, mapOf("name" to true))
        }
        expectIssue("INVALID_PARAMS") {
            fake.rpc.applyBuddyPanel("bot_a", page, panel, mapOf("permission" to "trusted"))
        }
        expectIssue("INVALID_PARAMS") {
            fake.rpc.applyBuddyPanel("bot_a", page, panel, mapOf("description" to "x".repeat(65_537)))
        }
        assertEquals(blockCount, fake.calls.size)

        val receipt = fake.rpc.applyBuddyPanel("bot_a", page, panel, mapOf(
            "description" to "New about", "enabled" to false, "permission" to "auto"
        ))
        assertEquals("已保存", receipt.notice)
        assertNull(receipt.navigateId)
        val request = fake.requests("maker:remote-resources:invoke").single()
        assertEquals("bot_a", request.getJSONObject("resourceRef").getString("id"))
        assertEquals("bound-profile-id", request.getString("actionId"))
        val input = request.getJSONObject("input")
        assertEquals(setOf("description", "enabled", "permission"), input.keys().asSequence().toSet())
        assertEquals("New about", input.getString("description"))
        assertEquals(false, input.getBoolean("enabled"))
        assertEquals("auto", input.getString("permission"))
        assertFalse(input.has("name"))
    }

    @Test fun applyRejectsWrongPagePanelDisabledOrUnsupportedActionsAndMissingInputField() = runBlocking {
        val fake = Fake()
        fake.get = { profilePage() }
        fake.invoke = { successEffects() }
        val page = fake.rpc.readBuddyPage("bot_a")
        val panel = page.panels.first { it.id == "profile" }
        val otherPanel = page.panels.drop(1).first()
        val callsBefore = fake.calls.size
        expectIssue("UNSUPPORTED") {
            fake.rpc.applyBuddyPanel("bot_a", page, otherPanel, emptyMap())
        }
        expectIssue("INVALID_PARAMS") {
            fake.rpc.applyBuddyPanel("bot_b", page, panel, mapOf("name" to "X"))
        }
        // Construct a page from another read: the panel is no longer attached to it.
        val secondPage = fake.rpc.readBuddyPage("bot_a")
        expectIssue("PRECONDITION_FAILED") {
            fake.rpc.applyBuddyPanel("bot_a", secondPage, panel, mapOf("name" to "X"))
        }
        val disabledResponse = profilePage(disabled = true)
        fake.get = { disabledResponse }
        val disabledPage = fake.rpc.readBuddyPage("bot_a")
        val disabledPanel = disabledPage.panels.first { it.id == "profile" }
        expectIssue("PRECONDITION_FAILED") {
            fake.rpc.applyBuddyPanel("bot_a", disabledPage, disabledPanel, mapOf("name" to "X"))
        }
        assertTrue(fake.requests("maker:remote-resources:invoke").isEmpty())
        assertEquals(callsBefore + 2, fake.calls.size) // two reads only; no writes
    }

    @Test fun applySupportsFieldlessAndDeleteActionsWithDynamicIds() = runBlocking {
        val fake = Fake()
        val actions = JSONArray()
            .put(action("arbitrary-restart-7", localized("Restart", "Restart", "重启"), JSONArray()))
            .put(action("arbitrary-delete-9", localized("Delete", "Delete", "删除"), JSONArray()
                .put(field("keepLocalProject", localized("Keep local project", "Keep local project", "保留本地项目"), "toggle")),
                tone = "destructive", confirmation = JSONObject().put("title", localized("Delete", "Delete", "删除"))
                    .put("confirmLabel", localized("Delete", "Delete", "删除"))))
        val blocks = JSONArray()
            .put(formBlock("restart", primitive = "action", actionId = "arbitrary-restart-7", text = "Restart"))
            .put(formBlock("delete", primitive = "action", actionId = "arbitrary-delete-9", text = "Delete"))
        fake.get = { response("bot_a", "Buddy", blocks, actions) }
        fake.invoke = { request ->
            if (request.getString("actionId") == "arbitrary-restart-7") {
                successEffects(toast = localized("Restarted", "Restarted", "已重启"))
            } else {
                successEffects(toast = localized("Deleted", "Deleted", "已删除"))
            }
        }
        val page = fake.rpc.readBuddyPage("bot_a")
        val restart = page.panels.first { it.id == "restart" }
        val delete = page.panels.first { it.id == "delete" }
        assertEquals("arbitrary-restart-7", restart.action!!.id)
        assertTrue(restart.values.isEmpty())
        assertEquals("arbitrary-delete-9", delete.action!!.id)
        assertTrue(delete.action!!.destructive)
        assertEquals("删除", delete.action!!.confirmation!!.title)
        assertEquals("", delete.action!!.confirmation!!.body)
        assertEquals("keepLocalProject", delete.action!!.fields.single().id)

        val restartReceipt = fake.rpc.applyBuddyPanel("bot_a", page, restart, emptyMap())
        assertEquals("已重启", restartReceipt.notice)
        val deleteReceipt = fake.rpc.applyBuddyPanel("bot_a", page, delete, mapOf("keepLocalProject" to true))
        assertEquals("已删除", deleteReceipt.notice)
        val invoke = fake.requests("maker:remote-resources:invoke")
        assertEquals(listOf("arbitrary-restart-7", "arbitrary-delete-9"), invoke.map { it.getString("actionId") })
        assertEquals(0, invoke.first().getJSONObject("input").length())
        assertEquals(true, invoke.last().getJSONObject("input").getBoolean("keepLocalProject"))
    }

    @Test fun readErrorsAndMalformedResponsesUseAgreedCodes() = runBlocking {
        val fake = Fake()
        fake.get = { throw LinkError("CHANNEL_NOT_ALLOWED") }
        expectIssue("UNSUPPORTED") { fake.rpc.readBuddyPage("bot_a") }
        fake.get = { throw LinkError("DEVICE_OFFLINE") }
        expectIssue("OFFLINE") { fake.rpc.readBuddyPage("bot_a") }
        fake.get = { throw LinkError("TIMEOUT") }
        expectIssue("OFFLINE") { fake.rpc.readBuddyPage("bot_a") }
        fake.get = { throw LinkError("IPC_ERROR", "[PRECONDITION_FAILED] changed") }
        expectIssue("PRECONDITION_FAILED") { fake.rpc.readBuddyPage("bot_a") }
        fake.get = { throw IllegalStateException("connection lost") }
        expectIssue("OFFLINE") { fake.rpc.readBuddyPage("bot_a") }
        fake.get = { throw LoginRequired() }
        expectIssue("OFFLINE") { fake.rpc.readBuddyPage("bot_a") }

        val badRef = response("bot_b", "Buddy")
        fake.get = { badRef }
        expectIssue("INVALID_PARAMS") { fake.rpc.readBuddyPage("bot_a") }
        fake.get = { JSONObject().put("ref", ref("bot_a")).put("revision", "r") }
        expectIssue("INVALID_PARAMS") { fake.rpc.readBuddyPage("bot_a") }
        fake.get = { response("bot_a", 42) }
        expectIssue("INVALID_PARAMS") { fake.rpc.readBuddyPage("bot_a") }
        fake.get = { response("bot_a", "Buddy").put("actions", "bad") }
        expectIssue("INVALID_PARAMS") { fake.rpc.readBuddyPage("bot_a") }
        fake.get = { JSONObject().put("ok", false).put("errorCode", "PRECONDITION_FAILED") }
        expectIssue("PRECONDITION_FAILED") { fake.rpc.readBuddyPage("bot_a") }
        Unit
    }

    @Test fun applyErrorsMapDeterministicallyAndTimeoutsNeverRetry() = runBlocking {
        val fake = Fake()
        suspend fun attempt(error: Throwable, expected: String) {
            fake.get = { profilePage() }
            val page = fake.rpc.readBuddyPage("bot_a")
            val panel = page.panels.first { it.id == "profile" }
            fake.invoke = { throw error }
            val before = fake.requests("maker:remote-resources:invoke").size
            expectIssue(expected) { fake.rpc.applyBuddyPanel("bot_a", page, panel, mapOf("name" to "X")) }
            assertEquals(before + 1, fake.requests("maker:remote-resources:invoke").size)
        }
        attempt(LinkError("ALREADY_EXISTS"), "ALREADY_EXISTS")
        attempt(LinkError("INVALID_PARAMS"), "INVALID_PARAMS")
        attempt(LinkError("PRECONDITION_FAILED"), "PRECONDITION_FAILED")
        attempt(LinkError("UNSUPPORTED_CAPABILITY"), "UNSUPPORTED")
        attempt(LinkError("DEVICE_OFFLINE"), "OFFLINE")
        attempt(LinkError("TIMEOUT"), "UNCONFIRMED")
        attempt(LinkError("NETWORK_ERROR"), "UNCONFIRMED")
        attempt(IllegalStateException("broken transport"), "UNCONFIRMED")
        attempt(LoginRequired(), "OFFLINE")

        fake.get = { profilePage() }
        val page = fake.rpc.readBuddyPage("bot_a")
        val panel = page.panels.first { it.id == "profile" }
        fake.invoke = { JSONObject().put("ok", false).put("errorCode", "ALREADY_EXISTS") }
        expectIssue("ALREADY_EXISTS") { fake.rpc.applyBuddyPanel("bot_a", page, panel, mapOf("name" to "X")) }

        fake.get = { profilePage() }
        val page2 = fake.rpc.readBuddyPage("bot_a")
        fake.invoke = { JSONObject().put("actionId", "different").put("effects", JSONArray()) }
        expectIssue("UNCONFIRMED") {
            fake.rpc.applyBuddyPanel("bot_a", page2, page2.panels.first { it.id == "profile" }, mapOf("name" to "X"))
        }
        fake.get = { profilePage() }
        val page3 = fake.rpc.readBuddyPage("bot_a")
        fake.invoke = { JSONObject().put("collectionId", "other").put("effects", JSONArray()) }
        expectIssue("UNCONFIRMED") {
            fake.rpc.applyBuddyPanel("bot_a", page3, page3.panels.first { it.id == "profile" }, mapOf("name" to "X"))
        }
        Unit
    }
}
