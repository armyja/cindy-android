package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class TaskPermissionsEvidenceTest : LocalizedTest() {
    private fun request(
        tool: String,
        input: JSONObject,
        suggestions: JSONArray? = null,
        metadata: JSONObject? = null,
        description: String = "Review this action",
        requestId: String = "codex:c:1",
        highRisk: Boolean? = null
    ) = JSONObject().put("kind", "permission").put("requestId", requestId)
        .put("toolName", tool).put("input", input).put("description", description)
        .apply {
            if (suggestions != null) put("suggestions", suggestions)
            if (metadata != null) put("metadata", metadata)
            if (highRisk != null) put("highRisk", highRisk)
        }

    private fun item(request: JSONObject) = JSONObject().put("request", request).put("persistId", "history")
    private fun suggestions(vararg items: JSONObject) = JSONArray().apply { items.forEach { put(it) } }
    private fun sessionSessionApproval() = JSONObject().put("type", "codexSessionApproval").put("destination", "session")
    private fun addRules(vararg rules: JSONObject) = JSONObject().put("type", "addRules")
        .put("destination", "session").put("behavior", "allow").put("rules", JSONArray().apply { rules.forEach { put(it) } })
    private fun rule(tool: String, content: String? = null) = JSONObject().put("toolName", tool).apply {
        if (content != null) put("ruleContent", content)
    }
    private fun groupAvatar(prefix: String = "data:image/jpeg;base64,") =
        prefix + Base64.getEncoder().encodeToString(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
    private fun avatarInput(prefix: String = "data:image/jpeg;base64,", groupId: String? = "group-1") = JSONObject().apply {
        put("preview", groupAvatar(prefix))
        if (groupId != null) put("groupId", groupId)
    }
    private fun installInput(
        origin: String? = "market",
        operation: String = "install",
        ghost: String = "weather-chip",
        version: String = "1.0.0",
        source: JSONObject? = null,
        sourceChanged: Boolean? = null
    ) = JSONObject().apply {
        put("ghost_id", ghost)
        put("version", version)
        put("operation", operation)
        if (origin != null) put("origin", origin)
        if (source != null) put("source", source)
        if (sourceChanged != null) put("originSourceChanged", sourceChanged)
    }
    private fun marketSource(
        kind: String = "git",
        repository: String = "github.com/acme/plugins",
        ref: String? = "main",
        sourceId: String = "AbCdEfGhIjKlMnOpQrStUv"
    ) = JSONObject().put("kind", kind).put("sourceId", sourceId).apply {
        if (kind == "git") {
            put("repository", repository)
            if (ref != null) put("ref", ref)
        }
    }

    private inner class Desktop(row: JSONObject = item(request("Read", JSONObject().put("file_path", "/work/a")))) : TaskRpc {
        var active = true
        var pending = JSONArray().put(row)
        var reads = 0
        val decisions = mutableListOf<JSONObject>()
        var reading: suspend () -> Unit = {}
        var receipt: () -> Any? = { JSONObject().put("accepted", true) }
        val cards = TaskPermissions(this, "pc") { active }
        fun show() = cards.snapshot("session", pending)
        override suspend fun invoke(channel: String, args: JSONArray): Any? = when (channel) {
            "maker:get-pending-interactions" -> {
                reads++
                assertEquals("""["session"]""", args.toString())
                reading()
                pending
            }
            "maker:resolve-interaction" -> {
                assertEquals(2, args.length())
                decisions.add(args.getJSONObject(1))
                receipt()
            }
            else -> error("Unexpected RPC")
        }
    }

    private suspend fun expectIssue(block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue("expected PermissionIssue but got $error", error is PermissionIssue)
    }

    @Test fun genericUnknownAndMcpToolsCanBeAllowedOnceOrDenied() = runTest {
        for (allow in listOf(true, false)) {
            val d = Desktop(item(request("CustomTool", JSONObject().put("value", "safe"))))
            val card = d.show().single()
            assertEquals("CustomTool", card.toolName)
            assertEquals("safe", JSONObject(card.input).getString("value"))
            assertTrue(card.highRisk)
            assertFalse(d.cards.hasUnsupported)
            d.cards.decide(card, allow)
            val decision = d.decisions.single()
            assertEquals("permission", decision.getString("kind"))
            assertEquals(if (allow) "allow" else "deny", decision.getString("behavior"))
            assertEquals(if (allow) 2 else 3, decision.length())
        }
        val mcp = Desktop(item(request("mcp__example__lookup", JSONObject().put("query", "alpha"))))
        val card = mcp.show().single()
        assertEquals("mcp__example__lookup", card.toolName)
        assertTrue(card.input.contains("alpha"))
        assertFalse(mcp.cards.hasUnsupported)
        assertTrue(runCatching { mcp.cards.decide(card, PermissionChoice.ONCE) }.isSuccess)
        assertEquals(1, mcp.decisions.size)
    }

    @Test fun sensitiveOrBlockedGenericNamesNeverFallBackToGenericApproval() {
        val blocked = listOf(
            "mcp__example__login", "mcp:example:oauth", "mcp__example__get_token",
            "mcp__example__permissions", "Custom.Login", "mcp:cindy:call_tool",
            "mcp:cindy_orca:call_tool", "mcp__example__", "write_stdin", "permissions"
        )
        for (name in blocked) {
            val d = Desktop(item(request(name, JSONObject().put("value", "safe"))))
            assertTrue(name, d.show().isEmpty())
            assertTrue(name, d.cards.hasUnsupported)
        }
        val d = Desktop(item(request("Cindy.Group.Avatar", avatarInput())))
        assertTrue(d.show().isEmpty())
        assertTrue(d.cards.hasUnsupported)
    }

    @Test fun mcpUrlShowsOnlyValidatedHttpsAndPinsMailbox() = runTest {
        val url = "https://example.com/connect?mode=read"
        val d = Desktop(item(request("mcp_url", JSONObject().put("url", url).put("serverName", "Example"))))
        val card = d.show().single()
        assertEquals(url, card.reviewUrl)
        assertNull(card.avatarJpeg)
        assertNull(card.installSummary)
        assertFalse(card.highRisk)
        assertTrue(card.sessionScope.isEmpty())
        d.cards.decide(card, true)
        val decision = d.decisions.single()
        assertEquals("allow", decision.getString("behavior"))
        assertEquals(2, decision.length())
        assertFalse(decision.has("updatedInput"))
        assertFalse(decision.has("permissionUpdates"))
        assertFalse(card.toString().contains("example.com"))
    }

    @Test fun mcpUrlRejectsNonHttpsCredentialsEncodedControlsAndDirectionals() {
        val badUrls = listOf(
            "http://example.com/connect",
            "https://user:secret@example.com/connect",
            "https://user@example.com/connect",
            "https://example.com/connect?token=secret",
            "https://example.com/connect?access_token=secret",
            "https://example.com/connect?api_key=secret",
            "https://example.com/connect?password=secret",
            "https://example.com/connect?%74oken=secret",
            "https://example.com/connect?foo=1%26token=secret",
            "https://example.com/%0aconnect",
            "https://example.com/%0d%0a",
            "https://example.com/%e2%80%aeconnect",
            "https://example.com/\u202Econnect",
            "https://example.com/%00connect",
            "https://example.com/connect?bad=%zz",
            "https://example.com/connect#token=secret",
            "https://example.com:99999/connect",
            "https://exa mple.com/connect"
        )
        for (url in badUrls) {
            val d = Desktop(item(request("mcp_url", JSONObject().put("url", url))))
            assertTrue(url, d.show().isEmpty())
            assertTrue(url, d.cards.hasUnsupported)
        }
        val extra = Desktop(item(request("mcp_url", JSONObject().put("url", "https://example.com").put("extra", "x"))))
        assertTrue(extra.show().isEmpty())
        assertTrue(extra.cards.hasUnsupported)
    }

    @Test fun groupAvatarValidatesJpegPrefixAndEmitsOnlyProtocolPreviewAck() = runTest {
        val raw = groupAvatar()
        val encoded = raw.substringAfter("data:image/jpeg;base64,")
        val d = Desktop(item(request(
            "cindy.group.avatar",
            JSONObject().put("groupId", "group-1").put("preview", raw),
            metadata = JSONObject().put("hostOwnedConfirmation", "group_avatar")
        )))
        val card = d.show().single()
        assertEquals(encoded, card.avatarJpeg)
        assertNull(card.reviewUrl)
        assertNull(card.installSummary)
        assertFalse(card.highRisk)
        assertTrue(card.sessionScope.isEmpty())
        assertFalse(card.input.contains("preview"))
        assertFalse(card.input.contains(encoded))
        assertEquals("group-1", JSONObject(card.input).getString("groupId"))
        assertFalse(card.toString().contains(encoded))
        d.cards.decide(card, true)
        val decision = d.decisions.single()
        assertEquals(3, decision.length())
        assertEquals("allow", decision.getString("behavior"))
        val updated = decision.getJSONObject("updatedInput")
        assertEquals(1, updated.length())
        assertEquals("codex:c:1", updated.getString("groupAvatarPreview"))
        assertFalse(decision.has("permissionUpdates"))
        assertFalse(decision.toString().contains(encoded))
        assertFalse(decision.toString().contains("data:image"))
    }

    @Test fun groupAvatarDenyAndSessionChoiceAreStrictlySeparated() = runTest {
        val d = Desktop(item(request("cindy.group.avatar", JSONObject().put("preview", groupAvatar()))))
        val card = d.show().single()
        assertTrue(runCatching { d.cards.decide(card, PermissionChoice.SESSION) }.exceptionOrNull() is PermissionIssue)
        assertTrue(d.decisions.isEmpty())
        d.cards.decide(card, false)
        val decision = d.decisions.single()
        assertEquals("deny", decision.getString("behavior"))
        assertEquals(3, decision.length())
        assertEquals("User denied", decision.getString("reason"))
        assertFalse(decision.has("updatedInput"))
    }

    @Test fun groupAvatarRejectsWrongTypePrefixLengthMetadataAndCase() {
        val invalid = listOf(
            request("cindy.group.avatar", avatarInput("data:image/png;base64,")),
            request("cindy.group.avatar", JSONObject().put("preview", groupAvatar().substringAfter("data:image/jpeg;base64,"))),
            request("cindy.group.avatar", JSONObject().put("preview", "data:image/jpeg;base64,AAAA")),
            request("cindy.group.avatar", JSONObject().put("preview", "data:image/jpeg;base64,!!!!")),
            request("cindy.group.avatar", JSONObject().put("preview", "data:image/jpeg;base64,")),
            request("cindy.group.avatar", JSONObject().put("preview", groupAvatar()).put("extra", "x")),
            request("cindy.group.avatar", avatarInput(),
                metadata = JSONObject().put("hostOwnedConfirmation", "shared_provider_credential")),
            request("Cindy.Group.Avatar", avatarInput()),
            request("CINDY.GROUP.AVATAR", avatarInput())
        )
        for (raw in invalid) {
            val d = Desktop(item(raw))
            assertTrue(d.show().isEmpty())
            assertTrue(d.cards.hasUnsupported)
        }
        val huge = ByteArray(160 * 1024 + 1)
        huge[0] = 0xFF.toByte(); huge[1] = 0xD8.toByte(); huge[2] = 0xFF.toByte()
        huge[huge.size - 2] = 0xFF.toByte(); huge[huge.size - 1] = 0xD9.toByte()
        val big = Desktop(item(request("cindy.group.avatar", JSONObject().put(
            "preview", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(huge)
        ))))
        assertTrue(big.show().isEmpty())
        assertTrue(big.cards.hasUnsupported)
    }

    @Test fun pluginInstallShowsSafeSummaryAndFullReviewInput() = runTest {
        val d = Desktop(item(request(
            "cindy.plugin.install",
            installInput(origin = "custom-market", source = marketSource()),
            metadata = JSONObject().put("hostOwnedConfirmation", "plugin_install"),
            description = "Install plugin weather-chip 1.0.0\nPermissions"
        )))
        val card = d.show().single()
        assertNotNull(card.installSummary)
        assertTrue(card.installSummary!!.contains("weather-chip"))
        assertTrue(card.installSummary!!.contains("1.0.0"))
        assertTrue(card.installSummary!!.contains("github.com/acme/plugins"))
        assertFalse(card.installSummary!!.contains("AbCdEfGhIjKlMnOpQrStUv"))
        val input = JSONObject(card.input)
        assertEquals("weather-chip", input.getString("ghost_id"))
        assertEquals("1.0.0", input.getString("version"))
        assertEquals("install", input.getString("operation"))
        assertEquals("custom-market", input.getString("origin"))
        assertFalse(card.highRisk)
        assertTrue(card.sessionScope.isEmpty())
        assertFalse(card.toString().contains("weather-chip"))
        d.cards.decide(card, true)
        val decision = d.decisions.single()
        assertEquals("allow", decision.getString("behavior"))
        assertEquals(2, decision.length())
        assertFalse(decision.has("permissionUpdates"))
        assertFalse(decision.has("updatedInput"))
    }

    @Test fun pluginInstallForgeSuggestionIsNeverSubmittedAsSession() = runTest {
        val forge = suggestions(JSONObject().put("type", "pluginInstallAlwaysAllowForge")
            .put("destination", "localSettings"))
        val d = Desktop(item(request(
            "cindy.plugin.install",
            installInput(origin = "forge", operation = "update"),
            suggestions = forge,
            metadata = JSONObject().put("hostOwnedConfirmation", "plugin_install")
        )))
        val card = d.show().single()
        assertTrue(card.sessionScope.isEmpty())
        assertTrue(runCatching { d.cards.decide(card, PermissionChoice.SESSION) }.exceptionOrNull() is PermissionIssue)
        assertTrue(d.decisions.isEmpty())
        d.cards.decide(card, true)
        val decision = d.decisions.single()
        assertEquals("allow", decision.getString("behavior"))
        assertEquals(2, decision.length())
        assertFalse(decision.has("permissionUpdates"))

        val spoofed = Desktop(item(request(
            "cindy.plugin.install",
            installInput(origin = "market"),
            suggestions = forge
        )))
        assertTrue(spoofed.show().isEmpty())
        assertTrue(spoofed.cards.hasUnsupported)
    }

    @Test fun pluginInstallRejectsUnknownSourcesMalformedIdentityAndCaseVariants() {
        val badInputs = listOf(
            installInput(origin = null),
            installInput(origin = "unknown"),
            installInput(origin = "custom-market"),
            installInput(origin = "custom-market", source = marketSource(sourceId = "short")),
            installInput(origin = "custom-market", source = marketSource(repository = "https://user:pass@github.com/a/b")),
            installInput(origin = "custom-market", source = marketSource(repository = "github.com/acme")),
            installInput(origin = "custom-market", source = marketSource(ref = "-bad")),
            installInput(origin = "custom-market", source = marketSource().put("extra", "x")),
            installInput(origin = "market", source = marketSource()),
            installInput(origin = "local-file", sourceChanged = true),
            installInput(origin = "market", operation = "replace"),
            installInput(ghost = "bad id"),
            installInput(version = "1.0 0"),
            installInput(origin = "market").put("extra", "x")
        )
        for (input in badInputs) {
            val d = Desktop(item(request(
                "cindy.plugin.install", input,
                metadata = JSONObject().put("hostOwnedConfirmation", "plugin_install")
            )))
            assertTrue(input.toString(), d.show().isEmpty())
            assertTrue(input.toString(), d.cards.hasUnsupported)
        }
        val wrongMeta = Desktop(item(request(
            "cindy.plugin.install", installInput(),
            metadata = JSONObject().put("hostOwnedConfirmation", "shared_provider_credential")
        )))
        assertTrue(wrongMeta.show().isEmpty())
        assertTrue(wrongMeta.cards.hasUnsupported)
        for (name in listOf("Cindy.Plugin.Install", "CINDY.PLUGIN.INSTALL")) {
            val d = Desktop(item(request(name, installInput(),
                metadata = JSONObject().put("hostOwnedConfirmation", "plugin_install"))))
            assertTrue(name, d.show().isEmpty())
            assertTrue(name, d.cards.hasUnsupported)
        }
    }

    @Test fun lowRiskSessionSuggestionsAreDescribedAndSubmittedExactlyOnce() = runTest {
        val suggestion = sessionSessionApproval()
        val d = Desktop(item(request("Read", JSONObject().put("file_path", "/work/a"),
            suggestions = suggestions(suggestion))))
        val card = d.show().single()
        assertFalse(card.highRisk)
        assertEquals(1, card.sessionScope.size)
        assertTrue(card.sessionScope.single().contains("Read"))
        assertFalse(d.cards.hasUnsupported)
        d.cards.decide(card, PermissionChoice.SESSION)
        val decision = d.decisions.single()
        assertEquals("allow", decision.getString("behavior"))
        assertEquals(3, decision.length())
        assertEquals(
            suggestions(suggestion).toString(),
            decision.getJSONArray("permissionUpdates").toString()
        )
        assertFalse(decision.has("updatedInput"))
        assertTrue(runCatching { d.cards.decide(card, PermissionChoice.ONCE) }.isFailure)
        assertEquals(1, d.decisions.size)
        assertEquals(1, d.reads)

        val once = Desktop(item(request("Read", JSONObject().put("file_path", "/work/a"),
            suggestions = suggestions(suggestion))))
        val onceCard = once.show().single()
        once.cards.decide(onceCard, true)
        val onceDecision = once.decisions.single()
        assertEquals(2, onceDecision.length())
        assertFalse(onceDecision.has("permissionUpdates"))
    }

    @Test fun highRiskAndTamperedSuggestionsNeverOfferOrSubmitSession() = runTest {
        val bash = Desktop(item(request("Bash", JSONObject().put("command", "pwd"),
            suggestions = suggestions(sessionSessionApproval()))))
        val bashCard = bash.show().single()
        assertTrue(bashCard.highRisk)
        assertTrue(bashCard.sessionScope.isEmpty())
        assertTrue(runCatching { bash.cards.decide(bashCard, PermissionChoice.SESSION) }.exceptionOrNull() is PermissionIssue)
        assertEquals(0, bash.reads)
        assertTrue(bash.decisions.isEmpty())

        val spread = Desktop(item(request("Bash", JSONObject().put("command", "pwd"),
            suggestions = suggestions(addRules(rule("Bash"))))))
        val spreadCard = spread.show().single()
        assertTrue(spreadCard.highRisk)
        assertTrue(spreadCard.sessionScope.isEmpty())

        val extraKey = Desktop(item(request("Read", JSONObject().put("file_path", "/work/a"),
            suggestions = suggestions(sessionSessionApproval().put("mode", "bypassPermissions")))))
        val extraCard = extraKey.show().single()
        assertTrue(extraCard.sessionScope.isEmpty())
        assertTrue(runCatching { extraKey.cards.decide(extraCard, PermissionChoice.SESSION) }.isFailure)

        val mismatchedRule = Desktop(item(request("Read", JSONObject().put("file_path", "/work/a"),
            suggestions = suggestions(addRules(rule("Bash", "rm:*"))))))
        val mismatchCard = mismatchedRule.show().single()
        assertFalse(mismatchCard.highRisk)
        assertTrue(mismatchCard.sessionScope.isEmpty())
        mismatchedRule.cards.decide(mismatchCard, true)
        assertEquals(2, mismatchedRule.decisions.single().length())
    }

    @Test fun persistentCredentialAndSetModeSuggestionsStayOnDesktop() {
        val rows = listOf(
            request("Read", JSONObject().put("file_path", "/work/a"), suggestions = suggestions(
                JSONObject().put("type", "codexSessionApproval").put("destination", "localSettings"))),
            request("Read", JSONObject().put("file_path", "/work/a"), suggestions = suggestions(
                JSONObject().put("type", "providerShareCredentialSessionApproval").put("destination", "session"))),
            request("Read", JSONObject().put("file_path", "/work/a"), suggestions = suggestions(
                JSONObject().put("type", "setMode").put("destination", "session").put("mode", "bypassPermissions"))),
            request("Read", JSONObject().put("file_path", "/work/a"), suggestions = suggestions(
                JSONObject().put("type", "addRules").put("destination", "session")
                    .put("behavior", "allow").put("mode", "bypassPermissions")))
        )
        // The last row is a recognized addRules shape with unknown extra field: it may only be allowed once without session.
        for ((index, raw) in rows.withIndex()) {
            val d = Desktop(item(raw))
            val cards = d.show()
            if (index < 3) {
                assertTrue(index.toString(), cards.isEmpty())
                assertTrue(index.toString(), d.cards.hasUnsupported)
            } else {
                assertEquals(1, cards.size)
                assertTrue(cards.single().sessionScope.isEmpty())
            }
        }
    }

    @Test fun addRulesAndDirectoriesDescribeExactScopeIncludingEditFolders() = runTest {
        val rules = suggestions(
            addRules(rule("Read", "*.kt")),
            JSONObject().put("type", "addDirectories").put("destination", "session")
                .put("directories", JSONArray().put("/shared"))
        )
        val d = Desktop(item(request("Read", JSONObject().put("file_path", "/work/a"), suggestions = rules)))
        val card = d.show().single()
        assertTrue(card.sessionScope.any { it.contains("Read(*.kt)") })
        assertTrue(card.sessionScope.any { it.contains("/shared") })
        d.cards.decide(card, PermissionChoice.SESSION)
        val decision = d.decisions.single()
        assertEquals(rules.toString(), decision.getJSONArray("permissionUpdates").toString())
        assertEquals(rules.length(), decision.getJSONArray("permissionUpdates").length())

        val editRules = suggestions(addRules(rule("Edit", "//repo/app/\\[id\\]/a\\*b/c\\\\d/**")))
        val parsed = parsePermissionSuggestions(editRules, true, "Edit", null)
        assertFalse(parsed.unsupported)
        assertTrue(parsed.sessionScope.any { it.contains("/repo/app/[id]/a*b/c\\d") })
        assertEquals(editRules.toString(), parsed.sessionUpdates?.toString())
        val bashRules = suggestions(addRules(rule("Bash", "curl:*")))
        val parsedBash = parsePermissionSuggestions(bashRules, true, "Bash", null)
        assertTrue(parsedBash.sessionScope.any { it.contains("Bash(curl:*)") })
        val mixed = parsePermissionSuggestions(suggestions(addRules(rule("Bash", "curl:*"))), true, "Edit", null)
        assertTrue(mixed.sessionScope.isEmpty())

        val acp = Desktop(item(request("Read", JSONObject().put("file_path", "/work/a"),
            suggestions = suggestions(JSONObject().put("type", "acpSessionApproval").put("destination", "session")))))
        val acpCard = acp.show().single()
        assertTrue(acpCard.sessionScope.single().contains("Read"))
        acp.cards.decide(acpCard, PermissionChoice.SESSION)
        assertEquals("acpSessionApproval",
            acp.decisions.single().getJSONArray("permissionUpdates").getJSONObject(0).getString("type"))
    }

    @Test fun editRuleFolderMatchesOnlyConcretePortableFolders() {
        assertEquals("/repo", editRuleFolder("//repo/**"))
        assertEquals("/repo/app/[id]/a*b/c\\d", editRuleFolder("//repo/app/\\[id\\]/a\\*b/c\\\\d/**"))
        assertEquals("/资料/合同 (1)", editRuleFolder("//资料/合同 (1)/**"))
        for (bad in listOf(null, "", "//**", "///**", "///repo/**", "/repo/**", "//repo",
            "//repo/*/**", "//repo/a?b/**", "//repo/[ab]/**", "~/repo/**")) {
            assertNull(bad, editRuleFolder(bad ?: ""))
        }
    }

    @Test fun tamperingWithAuthoritativeSnapshotBeforeSessionWriteIsRejected() = runTest {
        val raw = suggestions(sessionSessionApproval())
        val d = Desktop(item(request("Read", JSONObject().put("file_path", "/work/a"), suggestions = raw)))
        val card = d.show().single()
        assertEquals(1, card.sessionScope.size)
        d.pending = JSONArray().put(item(request("Read", JSONObject().put("file_path", "/work/a"),
            suggestions = suggestions(addRules(rule("Read"))))))
        assertTrue(runCatching { d.cards.decide(card, PermissionChoice.SESSION) }.exceptionOrNull() is PermissionIssue)
        assertEquals(1, d.reads)
        assertTrue(d.decisions.isEmpty())

        val d2 = Desktop(item(request("Read", JSONObject().put("file_path", "/work/a"), suggestions = raw)))
        val card2 = d2.show().single()
        d2.pending = JSONArray().put(item(request("Read", JSONObject().put("file_path", "/work/a"), suggestions = raw)
            .put("highRisk", true)))
        assertTrue(runCatching { d2.cards.decide(card2, PermissionChoice.ONCE) }.exceptionOrNull() is PermissionIssue)
        assertEquals(1, d2.reads)
        assertTrue(d2.decisions.isEmpty())
    }
}
