package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TaskPermissionsTest : LocalizedTest() {
    private fun permission(
        name: String = "exec",
        input: JSONObject = JSONObject().put("command", "ls -la").put("cwd", "/work")
    ) = JSONObject().put("kind", "permission").put("requestId", "codex:c:1").put("toolUseId", "call")
        .put("toolName", name).put("input", input).put("description", "List files")
        .put("suggestions", JSONArray().put(JSONObject().put("type", "codexSessionApproval").put("destination", "session")))

    private fun item(request: JSONObject = permission()) =
        JSONObject().put("request", request).put("persistId", "history")

    private inner class Desktop : TaskRpc {
        var active = true
        var pending = JSONArray().put(item())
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
                assertEquals("codex:c:1", args.getString(0))
                decisions.add(args.getJSONObject(1))
                receipt()
            }
            else -> error("Unexpected RPC")
        }
    }

    @Test fun oneSnapshotFeedsQuestionsAndPermissionsWithoutSendingAnyDecision() = runTest {
        val desktop = Desktop()
        desktop.pending.put(item(JSONObject("""{"kind":"ask_user_question","requestId":"question",
            "questions":[{"question":"How?"}]}""")))
        val api = TaskQuestions(desktop) { desktop.active }
        var cards = emptyList<TaskPermission>()
        val questions = api.load("session") { cards = desktop.cards.snapshot("session", it) }
        assertEquals("question", questions.single().requestId)
        val card = cards.single()
        assertEquals("exec", card.toolName)
        assertEquals("ls -la", JSONObject(card.input).getString("command"))
        assertEquals("/work", JSONObject(card.input).getString("cwd"))
        assertTrue(card.highRisk)
        assertFalse(card.toString().contains("/work"))
        assertSame(card, desktop.show().single())
        assertEquals(1, desktop.reads)
        assertTrue(desktop.decisions.isEmpty())
        assertFalse(desktop.cards.hasUnsupported)
    }

    @Test fun sendsOnlyOneTimeAllowOrExplicitDenyAndNeverEchoesRulesOrInput() = runTest {
        for (allow in listOf(true, false)) {
            val d = Desktop()
            val card = d.show().single()
            d.cards.decide(card, allow)
            val decision = d.decisions.single()
            assertEquals("permission", decision.getString("kind"))
            assertEquals(if (allow) "allow" else "deny", decision.getString("behavior"))
            assertEquals(if (allow) 2 else 3, decision.length())
            if (!allow) assertEquals("User denied", decision.getString("reason"))
            assertFalse(decision.has("permissionUpdates"))
            assertFalse(decision.has("updatedInput"))
            assertTrue(d.show().isEmpty())
            assertTrue(runCatching { d.cards.decide(card, !allow) }.exceptionOrNull() is PermissionIssue)
            assertEquals(1, d.reads)
            assertEquals(1, d.decisions.size)
        }
    }

    @Test fun ordinaryFileAndCommandApprovalsKeepCompleteEvidence() {
        val d = Desktop()
        val requests = listOf(
            permission("Read", JSONObject().put("file_path", "/work/a")),
            permission("Bash", JSONObject().put("command", "pwd")),
            permission("Edit", JSONObject().put("file_path", "/work/a").put("old_string", "a").put("new_string", "b")),
            permission("file_change", JSONObject("""{"grantRoot":null,
                "changes":[{"path":"a","kind":{"type":"update"},"diff":"-a\n+b"}]}""")),
            permission("mcp__example__read_file", JSONObject().put("path", "/work/a"))
        )
        for (raw in requests) {
            val card = d.cards.snapshot("session", JSONArray().put(item(raw))).single()
            assertEquals(raw.getString("toolName"), card.toolName)
            assertEquals(raw.getJSONObject("input").toString(), JSONObject(card.input).toString())
            assertEquals(card.toolName != "Read", card.highRisk)
        }
    }

    @Test fun summarizesTheExecutableCommandAndQueryWithoutTrustingDisplayHints() {
        val d = Desktop()
        fun card(name: String, params: JSONObject): TaskPermission {
            d.pending = JSONArray().put(item(permission(name, params)))
            return d.show().single()
        }
        val command = JSONArray().put("echo").put("a b").put("x\ny").put("")
        val review = card("exec", JSONObject().put("cmd", command).put("displayCommand", "pwd")
            .put("workdir", "/repo")).reviewSummary()
        assertEquals("运行命令", review.action)
        assertEquals(command.toString(), review.subject)
        assertEquals("/repo", review.directory)
        assertFalse(review.toString().contains("/repo"))
        val grep = card("Grep", JSONObject().put("query", "a\nb").put("file_path", "code"))
        assertFalse(grep.highRisk)
        assertEquals("搜索文件内容", grep.reviewSummary().action)
        assertEquals("\"a\\nb\" → code", grep.reviewSummary().subject)
        val longCommand = "echo " + "x".repeat(1800)
        val long = card("Bash", JSONObject().put("command", longCommand))
        assertNull(long.reviewSummary().subject)
        assertEquals(longCommand, JSONObject(long.input).getString("command"))
        assertTrue(d.decisions.isEmpty())
    }

    @Test fun verifiesAndSummarizesIndexedChangesWithAOneTimeDecisionOnly() = runTest {
        val d = Desktop()
        val params = JSONObject("""{"changes":{
            "backup.sql":{"kind":"delete","diff":"-select 1"},
            "a.ts":{"type":"update","unified_diff":"+1","move_path":"b.ts"},
            "c.ts":{"kind":{"type":"add"},"content":"added"}
        }}""")
        d.pending = JSONArray().put(item(permission("apply_patch", params)))
        val card = d.show().single()
        assertTrue(card.highRisk)
        val review = card.reviewSummary()
        assertEquals("文件变更", review.action)
        assertEquals(setOf("删除 backup.sql", "编辑 a.ts → b.ts", "创建 c.ts"), review.subject!!.lines().toSet())
        assertEquals("+1", JSONObject(card.input).getJSONObject("changes").getJSONObject("a.ts").getString("unified_diff"))
        d.cards.decide(card, true)
        assertEquals("allow", d.decisions.single().getString("behavior"))
        assertEquals(2, d.decisions.single().length())
    }

    @Test fun movingAFileKeepsBothPathsAndAnyChangeRevokesThePreviousReview() = runTest {
        val d = Desktop()
        val params = JSONObject("""{"changes":[
            {"path":"a.ts","kind":{"type":"update","movePath":"b.ts"},"diff":""}
        ],"grantRoot":null}""")
        d.pending = JSONArray().put(item(permission("file_change", params)))
        val card = d.show().single()
        assertTrue(card.highRisk)
        assertEquals("编辑 a.ts → b.ts", card.reviewSummary().subject)
        params.getJSONArray("changes").getJSONObject(0).getJSONObject("kind").put("movePath", "different.ts")
        assertTrue(runCatching { d.cards.decide(card, true) }.exceptionOrNull() is PermissionIssue)
        assertTrue(d.decisions.isEmpty())
    }

    @Test fun incompleteConflictingOrSensitiveChangesStayOnTheDesktopAsAWhole() {
        val d = Desktop()
        val invalid = listOf(
            """{}""",
            """{"a":{"kind":"delete"}}""",
            """{"a":{"kind":"add","content":"ok"},"b":null}""",
            """{"a":{"kind":"add","path":"b","content":"x"}}""",
            """{"a":{"type":"delete","kind":"add","diff":"+1"}}""",
            """{"a":{"kind":"update","diff":"+1","unified_diff":"-3"}}""",
            """{"a":{"kind":"update","diff":"+1","movePath":"b","move_path":"c"}}""",
            """{"a":{"kind":"update","diff":"+1","mode":755}}""",
            """{"a":{"kind":"update","diff":"+1","move_path":"~/.ssh/config"}}""",
            """{"~/.ssh/config":{"kind":"add","content":"x"}}""",
            """{"[Content omitted: 4 more files]":{"kind":"add","content":"x"}}""",
            """[{"kind":"delete","path":"a","diff":"-1"},{"kind":"delete","path":"a","diff":"-2"}]""",
            """[{"kind":"add","path":"a","content":"ok"},"other"]"""
        )
        for (changes in invalid) {
            val params = JSONObject("""{"changes":$changes}""")
            d.pending = JSONArray().put(item(permission("file_change", params)))
            assertTrue(d.show().isEmpty())
            assertTrue(d.cards.hasUnsupported)
        }
        assertTrue(d.decisions.isEmpty())
    }

    @Test fun piTruncatedPreviewsStayOnDesktopEvenWithoutAnIncompleteFlag() = runTest {
        val d = Desktop()
        fun pi(name: String, input: JSONObject) = item(permission(name, input)
            .apply { remove("suggestions") }
            .put("metadata", JSONObject().put("provider", "pi").put("subagent", true)))
        fun edit(from: String, to: String) = JSONObject().put("oldText", from).put("newText", to)
        fun edits(vararg entries: Any) = JSONObject().put("path", "a.kt")
            .put("edits", JSONArray().apply { entries.forEach { put(it) } })
        val shortened = "[Content omitted: showing the first 400 of 15000 characters]\n" + "x".repeat(400)
        val complete = pi("edit", edits(edit("A", "B"), edit("C", "")))
        val partial = listOf(
            pi("write", JSONObject().put("path", "a.kt").put("content", shortened)),
            pi("edit", edits(edit("A", shortened))),
            pi("edit", edits(edit(shortened, "B"))),
            pi("edit", edits(edit("A", "B"), "[Content omitted: 5 more changes]")),
            pi("edit", edits(JSONObject().put("newText", "missing old text"))),
            pi("edit", edits(edit("A", "B"), JSONObject.NULL)),
            pi("bash", JSONObject().put("command", shortened))
        )
        for (row in partial) {
            d.pending = JSONArray().put(row)
            assertTrue(d.show().isEmpty())
            assertTrue(d.cards.hasUnsupported)
        }
        d.pending = JSONArray().put(complete)
        val shown = d.show().single()
        assertTrue(shown.highRisk)
        assertFalse(d.cards.hasUnsupported)
        d.pending = JSONArray().put(partial[1])
        assertTrue(runCatching { d.cards.decide(shown, true) }.exceptionOrNull() is PermissionIssue)
        assertTrue(d.decisions.isEmpty())
    }

    @Test fun desktopOnlyHintsStayScopedAndNeverMakeTheRequestActionable() {
        val d = Desktop()
        for (row in listOf(
            item().put("localOnly", true),
            item(permission().put("desktopOnly", true)),
            item(permission().put("remoteConfirmSupported", false)),
            item(permission().put("metadata", JSONObject().put("readOnly", true))),
        )) {
            assertTrue(d.cards.snapshot("session", JSONArray().put(row)).isEmpty())
            assertTrue(d.cards.hasUnsupported)
            assertTrue(d.cards.snapshot("session", JSONArray().put(row.put("sessionId", "other"))).isEmpty())
            assertFalse(d.cards.hasUnsupported)
        }
    }

    @Test fun claudeBashRetainsDecisionReasonAndAllowsOrdinaryTaskDirectories() {
        val d = Desktop()
        val request = permission("Bash", JSONObject().put("command", "pwd").put("cwd", "/work/task-12345678901"))
            .put("metadata", JSONObject().put("decisionReason", "Outside the selected folder"))
            .put("suggestions", JSONArray().put(JSONObject().put("type", "addRules")
                .put("destination", "session").put("behavior", "allow")))
        d.pending = JSONArray().put(item(request))
        val card = d.show().single()
        assertTrue(card.description.orEmpty().contains("Outside the selected folder"))
        assertTrue(card.highRisk)
    }

    @Test fun credentialStoresRequireDesktopReviewAcrossPlatforms() {
        val d = Desktop()
        for (path in listOf("""C:\Users\demo\.ssh\config""", """D:\data\.docker\config.json""",
            "/private/.netrc", "~/.npmrc", "/private/auth.json", "/example/id_ed25519", "test.pem",
            "/demo/sk-example-test-only")) {
            d.pending = JSONArray().put(item(permission("Read", JSONObject().put("file_path", path))))
            assertTrue(d.show().isEmpty())
            assertTrue(d.cards.hasUnsupported)
        }
    }

    @Test fun acpMustOfferARealOneTimeChoiceMatchingTheOperation() = runTest {
        val d = Desktop()
        fun acp(kind: String, option: String) = item(
            permission("Read", JSONObject().put("path", "a.kt"))
                .apply { remove("suggestions") }
                .put("metadata", JSONObject().put("permissionScope", "once").put("acpToolKind", kind)
                    .put("acpLocations", JSONArray().put(JSONObject().put("path", "/project/a.kt")))
                    .put("acpOptions", JSONArray().put(JSONObject().put("kind", option))
                        .put(JSONObject().put("kind", "reject_once"))))
        )
        for (row in listOf(acp("execute", "allow_once"), acp("read", "allow_always"),
            acp("delete", "allow_once"))) {
            d.pending = JSONArray().put(row)
            assertTrue(d.show().isEmpty())
            assertTrue(d.cards.hasUnsupported)
        }
        d.pending = JSONArray().put(acp("read", "allow_once"))
        val shown = d.show().single()
        assertTrue(shown.description.orEmpty().contains("/project/a.kt"))
        d.cards.decide(shown, true)
        assertEquals(2, d.decisions.single().length())
    }

    @Test fun refusesSensitiveIncompleteOrUnsupportedActionsWithoutShowingSecrets() {
        val d = Desktop()
        val actions = listOf(
            permission("mcp_url"), permission("write_stdin"), permission("permissions"),
            permission("cindy.plugin.install"), permission("cindy.group.avatar"), permission("request_user_input"),
            permission("mcp:cindy:call_tool"), permission("mcp__example__login"),
            permission("exec", JSONObject()), permission("exec", JSONObject().put("command", "sudo whoami")),
            permission("exec", JSONObject().put("command", "echo test\u202E")),
            permission("exec", JSONObject().put("command", "echo a\u0000b")),
            permission("exec", JSONObject().put("command", "x".repeat(20000))),
            permission("exec", JSONObject().put("command", "[REDACTED]")),
            permission("exec", JSONObject().put("command", "ls").put("sandbox_permissions", "require_escalated")),
            permission("exec", JSONObject().put("command", "ls").put("networkApprovalContext", JSONObject())),
            permission("file_change", JSONObject().put("grantRoot", "/work")),
            permission().put("metadata", JSONObject().put("hostOwnedConfirmation", "shared_provider_credential")),
            permission().put("metadata", JSONObject().put("permissionScope", "session")),
            permission().put("metadata", JSONObject().put("scope", "persistent")),
            permission().put("requiresLogin", true),
            permission().put("metadata", JSONObject().put("userInputKind", "tool_side_effect")),
            permission().put("inputIncomplete", true), permission().put("input", JSONObject.NULL),
            permission().put("suggestions", JSONArray().put(JSONObject()
                .put("destination", "localSettings").put("type", "pluginInstallAlwaysAllowForge"))),
            permission().put("metadata", JSONObject().put("nested", JSONArray().put(JSONObject().put("token", "private"))))
        )
        for (request in actions) {
            assertTrue(d.cards.snapshot("session", JSONArray().put(item(request))).isEmpty())
            assertTrue(request.optString("toolName"), d.cards.hasUnsupported)
        }
        assertTrue(d.decisions.isEmpty())
        assertEquals(0, d.reads)
    }

    @Test fun dropsExpiredResolvedAmbiguousAndWrongScopeRequests() {
        val d = Desktop()
        val now = System.currentTimeMillis()
        for (row in listOf(
            item().put("sessionId", "other"), item().put("requestId", "different"),
            item().put("deviceId", "other"), item().put("expiresAtMs", now - 1),
            item(permission().put("requestId", " ")), item(permission().put("expiresAt", "invalid")),
            item(permission().put("metadata", JSONObject().put("deviceId", "other"))),
            item(permission().put("remoteConfirmSupported", false)),
            item(permission().put("sessionId", "other")), item(permission().put("resolved", true)),
            item(permission().put("status", "withdrawn")), item(permission().put("kind", "plan_review"))
        )) assertTrue(d.cards.snapshot("session", JSONArray().put(row)).isEmpty())
        val valid = item(permission().put("deviceId", "pc").put("sessionId", "session")
            .put("expiresAt", now + 60000)).put("expiresAtMs", now + 50000)
        assertEquals(now + 50000, d.cards.snapshot("session", JSONArray().put(valid)).single().expiresAt)
        assertTrue(d.cards.snapshot("session", JSONArray().put(valid).put(item())).isEmpty())
        assertTrue(d.cards.snapshot("session", JSONArray().put(valid)
            .put(item(permission().put("kind", "ask_user_question")))).isEmpty())
        assertTrue(d.cards.snapshot("other", JSONArray().put(valid)).isEmpty())
    }

    @Test fun validatesTheWholeAuthoritativeRequestAgainBeforeWriting() = runTest {
        val mutations = listOf(
            JSONArray(), JSONArray().put(item()).put(item()),
            JSONArray().put(item().put("persistId", "different")),
            JSONArray().put(item(permission().put("toolUseId", "other"))),
            JSONArray().put(item(permission().put("sessionId", "other"))),
            JSONArray().put(item(permission().put("kind", "permission-change"))),
            JSONArray().put(item(permission().put("description", "updated"))),
            JSONArray().put(item(permission().put("metadata", JSONObject().put("permissionScope", "once")))),
            JSONArray().put(item(permission().put("input", JSONObject().put("command", "pwd")))),
            JSONArray().put(item(permission().put("expired", true)))
        )
        for (replacement in mutations) {
            val d = Desktop()
            val selected = d.show().single()
            d.pending = replacement
            assertTrue(runCatching { d.cards.decide(selected, true) }.exceptionOrNull() is PermissionIssue)
            assertEquals(1, d.reads)
            assertTrue(d.decisions.isEmpty())
        }
    }

    @Test fun rejectsForeignCopiedReplacedAndDismissedCardsEvenIfIdsAndTextMatch() = runTest {
        val d = Desktop()
        val original = d.show().single()
        val other = Desktop().show().single()
        d.cards.snapshot("session", JSONArray())
        val fresh = d.show().single()
        for (card in listOf(original, other, fresh.copy(), fresh.copy(input = "different"))) {
            assertTrue(runCatching { d.cards.decide(card, false) }.exceptionOrNull() is PermissionIssue)
        }
        d.cards.invalidate(fresh.requestId)
        assertTrue(d.show().isEmpty())
        assertTrue(runCatching { d.cards.decide(fresh, true) }.exceptionOrNull() is PermissionIssue)
        assertTrue(d.decisions.isEmpty())
        assertEquals(0, d.reads)
    }

    @Test fun revocationAndDismissalDuringPreflightPreventDispatch() = runTest {
        for (close in listOf(true, false)) {
            val d = Desktop()
            val card = d.show().single()
            d.reading = { if (close) d.active = false else d.cards.invalidate(card.requestId) }
            assertTrue(runCatching { d.cards.decide(card, true) }.exceptionOrNull() is PermissionIssue)
            assertTrue(d.decisions.isEmpty())
        }
    }

    @Test fun conflictingTapsAndMissingReceiptsCannotReplayAWrite() = runTest {
        val d = Desktop()
        val card = d.show().single()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        d.reading = { entered.complete(Unit); release.await() }
        val first = async { d.cards.decide(card, true) }
        entered.await()
        val second = async { runCatching { d.cards.decide(card, false) } }
        release.complete(Unit)
        first.await()
        assertTrue(second.await().isFailure)
        assertEquals(1, d.decisions.size)
        for (reply in listOf(null, JSONObject().put("accepted", false), JSONObject().put("accepted", "true"),
            JSONObject().put("accepted", true).put("requestId", "different"),
            JSONObject().put("accepted", true).put("deviceId", "other"), LinkError("TIMEOUT"))) {
            val desktop = Desktop()
            desktop.receipt = { if (reply is LinkError) throw reply else reply }
            val request = desktop.show().single()
            assertTrue(runCatching { desktop.cards.decide(request, true) }.isFailure)
            assertTrue(desktop.show().isEmpty())
            assertTrue(desktop.cards.hasUnsupported)
            assertTrue(runCatching { desktop.cards.decide(request, true) }.isFailure)
            assertEquals(1, desktop.decisions.size)
        }
    }

    @Test fun cancellationNeverFallsBackToAnotherChannel() = runTest {
        val desktop = Desktop()
        desktop.reading = { throw CancellationException() }
        val card = desktop.show().single()
        assertTrue(runCatching { desktop.cards.decide(card, false) }.exceptionOrNull() is CancellationException)
        assertTrue(desktop.decisions.isEmpty())
    }
}
