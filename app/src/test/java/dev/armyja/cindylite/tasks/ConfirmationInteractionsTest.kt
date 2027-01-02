package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ConfirmationInteractionsTest : LocalizedTest() {
    private fun issueRequest(id: String = "issue-1") = JSONObject()
        .put("kind", "issue_confirm")
        .put("requestId", id)
        .put("remoteConfirmSupported", true)
        .put("draft", JSONObject()
            .put("title", "Fix login")
            .put("body", "Steps\n## 相关日志")
            .put("type", "bug"))
        .put("env", JSONObject()
            .put("appVersion", "1.0.0")
            .put("platform", "Android")
            .put("arch", "arm64")
            .put("osVersion", "16")
            .put("harness", "codex")
            .put("modelId", "model-a")
            .put("region", "dev"))
        .put("submissionIdentity", JSONObject().put("kind", "platform").put("login", "cindy-bot"))
        .put("githubUserIdentity", JSONObject().put("kind", "github-user").put("login", "octo-user"))
        .put("suggestedPublicName", "Tester")

    private fun facts() = JSONObject()
        .put("orgSlug", "acme")
        .put("orgName", "Acme Org")
        .put("ghostId", "ghost-1")
        .put("name", "Editor")
        .put("version", "1.2.3")
        .put("sizeBytes", 2048)

    private fun lockedAudience() = JSONObject().put("kind", "locked")

    private fun editableAudience(
        initial: JSONObject = JSONObject().put("type", "all"),
        current: JSONObject = JSONObject().put("type", "matchAny").put("membershipIds", JSONArray().put("member-1")),
        unresolved: JSONArray = JSONArray(),
        members: JSONArray = JSONArray().put(JSONObject()
            .put("membershipId", "member-1").put("displayName", "Member One")
            .put("email", "member@example.invalid")
            .put("department", JSONObject().put("id", "dept-1").put("name", "Engineering"))),
        write: JSONObject? = JSONObject().put("expectedVisibilityRevision", "rev-1").put("explicit", false)
    ) = JSONObject()
        .put("kind", "editable")
        .put("isNew", true)
        .put("current", current)
        .put("initial", initial)
        .put("members", members)
        .put("unresolved", unresolved)
        .apply { if (write != null) put("write", write) }

    private fun publishRequest(
        id: String = "publish-1",
        audience: JSONObject = lockedAudience(),
        facts: JSONObject = facts()
    ) = JSONObject()
        .put("kind", "plugin_publish_confirm")
        .put("requestId", id)
        .put("facts", facts)
        .put("audience", audience)

    private fun diagnosticsRequest(id: String = "diag-1") = JSONObject()
        .put("kind", "phone_diagnostics")
        .put("requestId", id)
        .put("revision", 4)
        .put("purpose", "Capture a connection issue after reproducing it")
        .put("computerName", "Studio Mac")

    private fun item(request: JSONObject, extra: JSONObject.() -> Unit = {}) =
        JSONObject().put("request", request).apply(extra)

    private fun rows(vararg items: JSONObject) = JSONArray().also { array ->
        for (item in items) array.put(item)
    }

    private inner class Fake(device: String? = "pc", private val sessionId: String = "s") : TaskRpc {
        var active = true
        var live = JSONArray()
        var reads = 0
        var readHook: () -> Unit = {}
        var receipt: () -> Any? = { JSONObject().put("accepted", true) }
        val resolvedIds = mutableListOf<String>()
        val writes = mutableListOf<JSONObject>()
        val api = ConfirmationInteractions(this, device) { active }

        fun cards() = api.snapshot(sessionId, live)

        override suspend fun invoke(channel: String, args: JSONArray): Any? = when (channel) {
            "maker:get-pending-interactions" -> {
                assertEquals(1, args.length())
                reads++
                readHook()
                live
            }
            "maker:resolve-interaction" -> {
                assertEquals(2, args.length())
                resolvedIds += args.getString(0)
                writes += args.getJSONObject(1)
                receipt()
            }
            else -> error("Unexpected RPC")
        }
    }

    private suspend fun assertIssueFailure(block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue("expected ConfirmationIssue, got $error", error is ConfirmationIssue)
        assertFalse(error!!.message.orEmpty().contains("Fix login"))
        assertFalse(error.message.orEmpty().contains("octo-user"))
        assertFalse(error.toString().contains("Fix login"))
    }

    @Test fun issueConfirmRequiresRemoteSupportAndValidatesEveryReviewField() {
        val valid = Fake().also { it.live = rows(item(issueRequest())) }
        val card = valid.cards().single()
        assertEquals("issue_confirm", card.kind)
        assertEquals("issue-1", card.requestId)
        assertEquals("s", card.sessionId)
        val issue = card.issue!!
        assertEquals("Fix login", issue.title)
        assertEquals("Steps\n## 相关日志", issue.body)
        assertEquals(IssueType.BUG, issue.type)
        assertEquals("platform", issue.submissionIdentity.kind)
        assertEquals("cindy-bot", issue.submissionIdentity.login)
        assertEquals("octo-user", issue.githubUserIdentity?.login)
        assertEquals("Tester", issue.suggestedPublicName)
        assertEquals("1.0.0", issue.environment["appVersion"])
        assertSame(card, valid.cards().single())

        val invalid = mutableListOf<JSONObject>()
        fun add(mutate: JSONObject.() -> Unit) {
            invalid += issueRequest().apply(mutate)
        }
        add { put("remoteConfirmSupported", false) }
        add { put("remoteConfirmSupported", "true") }
        add { remove("remoteConfirmSupported") }
        add { put("unknown", true) }
        add { getJSONObject("draft").put("extra", "x") }
        add { getJSONObject("draft").put("title", " ") }
        add { getJSONObject("draft").put("title", "x".repeat(201)) }
        add { getJSONObject("draft").put("title", "line\nbreak") }
        add { getJSONObject("draft").put("title", "[truncated] title") }
        add { getJSONObject("draft").put("body", "x".repeat(4501)) }
        add { getJSONObject("draft").put("body", "[Content omitted: logs]") }
        add { getJSONObject("draft").put("body", "password: fixture-secret") }
        add { getJSONObject("draft").put("body", "bad\u202Etext") }
        add { getJSONObject("draft").put("type", "question") }
        add { remove("env") }
        add { put("env", JSONObject()) }
        add { getJSONObject("env").put("token", "fixture") }
        add { getJSONObject("env").put("appVersion", "1.0\n2") }
        add { getJSONObject("env").put("appVersion", 10) }
        add { put("submissionIdentity", JSONObject().put("kind", "github-user").put("login", "octo-user")) }
        add { getJSONObject("submissionIdentity").put("login", "with space") }
        add { getJSONObject("submissionIdentity").put("extra", "x") }
        add { put("githubUserIdentity", JSONObject().put("kind", "platform").put("login", "cindy-bot")) }
        add { put("suggestedPublicName", "bad\nname") }
        add { put("suggestedPublicName", "x".repeat(101)) }
        add { put("metadata", JSONObject().put("deviceId", "other")) }
        add { put("expiresAt", 1) }
        add { put("status", "resolved") }
        add { put("decision", JSONObject().put("confirmed", true)) }
        for (request in invalid) {
            val fake = Fake().also { it.live = rows(item(request)) }
            assertTrue(fake.cards().isEmpty())
            assertTrue(fake.writes.isEmpty())
        }
        val invalidItem = Fake().also {
            it.live = rows(item(issueRequest()) { put("unknown", true) })
        }
        assertTrue(invalidItem.cards().isEmpty())
    }

    @Test fun issueDecisionsCarryOnlyReviewedFieldsAndNeverForgedIdentity() = runTest {
        val cancel = Fake().also { it.live = rows(item(issueRequest())) }
        val cancelCard = cancel.cards().single()
        cancel.api.decide(cancelCard, ConfirmationDecision.CancelIssue)
        assertEquals(listOf("issue-1"), cancel.resolvedIds)
        assertEquals(1, cancel.reads)
        assertEquals(2, cancel.writes.single().length())
        assertEquals("issue_confirm", cancel.writes.single().getString("kind"))
        assertEquals(false, cancel.writes.single().getBoolean("confirmed"))
        assertTrue(cancel.cards().isEmpty())
        assertIssueFailure { cancel.api.decide(cancelCard, ConfirmationDecision.CancelIssue) }
        assertEquals(1, cancel.writes.size)

        val github = Fake().also { it.live = rows(item(issueRequest())) }
        val githubCard = github.cards().single()
        github.api.decide(githubCard, ConfirmationDecision.ConfirmIssue(
            title = "  Updated title  ",
            body = "  Updated body  ",
            type = IssueType.FEATURE,
            identity = IssueIdentity("github-user", "octo-user"),
            publicName = null,
            uiLanguage = "zh-CN"
        ))
        val githubWrite = github.writes.single()
        assertEquals("issue_confirm", githubWrite.getString("kind"))
        assertEquals(true, githubWrite.getBoolean("confirmed"))
        assertEquals("Updated title", githubWrite.getString("title"))
        assertEquals("Updated body", githubWrite.getString("body"))
        assertEquals("feature", githubWrite.getString("type"))
        assertEquals("github-user", githubWrite.getJSONObject("submissionIdentity").getString("kind"))
        assertEquals("octo-user", githubWrite.getJSONObject("submissionIdentity").getString("login"))
        assertFalse(githubWrite.has("publicName"))
        assertEquals("zh-CN", githubWrite.getString("uiLanguage"))

        val platform = Fake().also { it.live = rows(item(issueRequest())) }
        val platformCard = platform.cards().single()
        platform.api.decide(platformCard, ConfirmationDecision.ConfirmIssue(
            title = "Title",
            body = "Body",
            type = IssueType.BUG,
            identity = IssueIdentity("platform", "cindy-bot"),
            publicName = "  Public Tester  ",
            uiLanguage = "en"
        ))
        val platformWrite = platform.writes.single()
        assertEquals("platform", platformWrite.getJSONObject("submissionIdentity").getString("kind"))
        assertEquals("Public Tester", platformWrite.getString("publicName"))
        assertEquals("en", platformWrite.getString("uiLanguage"))

        val base = Fake().also { it.live = rows(item(issueRequest())) }
        val card = base.cards().single()
        val bad = listOf(
            ConfirmationDecision.ConfirmIssue("T", "B", IssueType.BUG, IssueIdentity("platform", "other"), "Name"),
            ConfirmationDecision.ConfirmIssue("T", "B", IssueType.BUG, IssueIdentity("github-user", "other"), null),
            ConfirmationDecision.ConfirmIssue("T", "B", IssueType.BUG, IssueIdentity("platform", "cindy-bot"), null),
            ConfirmationDecision.ConfirmIssue("T", "B", IssueType.BUG, IssueIdentity("platform", "cindy-bot"), "x".repeat(101)),
            ConfirmationDecision.ConfirmIssue("T", "B", IssueType.BUG, IssueIdentity("platform", "cindy-bot"), "bad\nname"),
            ConfirmationDecision.ConfirmIssue("T", "B", IssueType.BUG, IssueIdentity("github-user", "octo-user"), "Name"),
            ConfirmationDecision.ConfirmIssue(" ", "B", IssueType.BUG, IssueIdentity("platform", "cindy-bot"), "Name"),
            ConfirmationDecision.ConfirmIssue("T", " ", IssueType.BUG, IssueIdentity("platform", "cindy-bot"), "Name"),
            ConfirmationDecision.ConfirmIssue("x".repeat(201), "B", IssueType.BUG, IssueIdentity("platform", "cindy-bot"), "Name"),
            ConfirmationDecision.ConfirmIssue("T", "x".repeat(4501), IssueType.BUG, IssueIdentity("platform", "cindy-bot"), "Name"),
            ConfirmationDecision.ConfirmIssue("T", "B", IssueType.BUG, IssueIdentity("platform", "cindy-bot"), "Name", "bad language"),
            ConfirmationDecision.CancelPluginPublish,
            ConfirmationDecision.DeclinePhoneDiagnostics
        )
        for (decision in bad) {
            assertIssueFailure { base.api.decide(card, decision) }
        }
        assertEquals(0, base.reads)
        assertTrue(base.writes.isEmpty())
        assertIssueFailure { base.api.decide(card.copy(), ConfirmationDecision.CancelIssue) }
        assertEquals(0, base.reads)
    }

    @Test fun issuePreflightRechecksExactLiveRowAndHonorsBackgroundInvalidationAndCancellation() = runTest {
        val replacements = listOf(
            JSONArray(),
            rows(item(issueRequest()), item(issueRequest())),
            rows(item(issueRequest().put("draft", JSONObject()
                .put("title", "Different").put("body", "Different").put("type", "feature")))),
            rows(item(issueRequest().put("deviceId", "other"))),
            rows(item(issueRequest().put("sessionId", "other"))),
            rows(item(issueRequest().put("env", JSONObject().put("appVersion", "2.0.0")))),
            rows(item(publishRequest())),
            rows(item(issueRequest().put("status", "resolved")))
        )
        for (replacement in replacements) {
            val fake = Fake().also { it.live = rows(item(issueRequest())) }
            val card = fake.cards().single()
            fake.live = replacement
            assertIssueFailure { fake.api.decide(card, ConfirmationDecision.CancelIssue) }
            assertTrue(fake.writes.isEmpty())
        }
        // A same-ID changed row cannot reuse the old card, but a fresh card can be reviewed.
        val changed = Fake().also { it.live = rows(item(issueRequest())) }
        val old = changed.cards().single()
        changed.live = rows(item(issueRequest().put("draft", JSONObject()
            .put("title", "New title").put("body", "New body").put("type", "bug"))))
        val fresh = changed.cards().single()
        assertNotSame(old, fresh)
        assertIssueFailure { changed.api.decide(old, ConfirmationDecision.CancelIssue) }
        assertTrue(changed.writes.isEmpty())

        for (action in 0..4) {
            val fake = Fake().also { it.live = rows(item(issueRequest())) }
            val card = fake.cards().single()
            fake.readHook = {
                when (action) {
                    0 -> fake.active = false
                    1 -> fake.api.invalidate("issue-1")
                    2 -> fake.api.invalidate()
                    3 -> throw CancellationException()
                    else -> fake.live = rows(item(issueRequest().put("expiresAt", 1)))
                }
            }
            val result = runCatching { fake.api.decide(card, ConfirmationDecision.CancelIssue) }
            assertTrue(result.isFailure)
            assertTrue(fake.writes.isEmpty())
        }

        val background = Fake().also { it.live = rows(item(issueRequest())) }
        val before = background.cards().single()
        background.active = false
        assertTrue(background.cards().isEmpty())
        assertIssueFailure { background.api.decide(before, ConfirmationDecision.CancelIssue) }
        background.active = true
        val after = background.cards().single()
        assertNotSame(before, after)
        background.api.decide(after, ConfirmationDecision.CancelIssue)
        assertEquals(1, background.writes.size)
    }

    @Test fun lostRejectedAndMisdirectedReceiptsAreSafeAndNeverReplay() = runTest {
        val replies = listOf(
            { null },
            { IOException("fixture") },
            { LinkError("TIMEOUT") },
            { JSONObject().put("accepted", false) },
            { JSONObject().put("accepted", "true") },
            { JSONObject().put("accepted", true).put("error", "fixture") },
            { JSONObject().put("accepted", true).put("ok", false) },
            { JSONObject().put("accepted", true).put("requestId", "other") },
            { JSONObject().put("accepted", true).put("sessionId", "other") },
            { JSONObject().put("accepted", true).put("deviceId", "other") },
            { JSONObject().put("accepted", true).put("kind", "other") }
        )
        for (reply in replies) {
            val fake = Fake().also { it.live = rows(item(issueRequest())) }
            val card = fake.cards().single()
            fake.receipt = { val value = reply(); if (value is Exception) throw value else value }
            assertIssueFailure { fake.api.decide(card, ConfirmationDecision.CancelIssue) }
            assertEquals(1, fake.writes.size)
            assertIssueFailure { fake.api.decide(card, ConfirmationDecision.CancelIssue) }
            assertEquals(1, fake.writes.size)
            assertTrue(fake.cards().isEmpty())
        }
        val accepted = Fake().also { it.live = rows(item(issueRequest())) }
        val card = accepted.cards().single()
        accepted.receipt = { JSONObject().put("accepted", true)
            .put("requestId", "issue-1").put("sessionId", "s").put("deviceId", "pc") }
        accepted.api.decide(card, ConfirmationDecision.CancelIssue)
        assertEquals(1, accepted.writes.size)
    }

    @Test fun pluginPublishLockedDeniedAndBlockedRespectRealCapabilities() = runTest {
        for (audience in listOf(
            JSONObject().put("kind", "locked"),
            JSONObject().put("kind", "locked").put("reason", "legacyRoles")
        )) {
            val fake = Fake().also { it.live = rows(item(publishRequest(audience = audience))) }
            val card = fake.cards().single()
            assertEquals("plugin_publish_confirm", card.kind)
            assertTrue(card.publish!!.audience.canConfirm)
            fake.api.decide(card, ConfirmationDecision.ConfirmPluginPublish())
            val write = fake.writes.single()
            assertEquals(2, write.length())
            assertEquals("plugin_publish_confirm", write.getString("kind"))
            assertEquals(true, write.getBoolean("confirmed"))
            assertFalse(write.has("visibilityAudience"))
        }
        val lockedForged = Fake().also { it.live = rows(item(publishRequest())) }
        val lockedCard = lockedForged.cards().single()
        assertIssueFailure { lockedForged.api.decide(
            lockedCard, ConfirmationDecision.ConfirmPluginPublish(PublishVisibility.All)
        ) }
        assertEquals(0, lockedForged.reads)
        lockedForged.api.decide(lockedCard, ConfirmationDecision.CancelPluginPublish)
        assertEquals(false, lockedForged.writes.single().getBoolean("confirmed"))

        for (reason in listOf("forbidden", "archived", "commonManaged", "repositoryManaged")) {
            val fake = Fake().also { it.live = rows(item(publishRequest(
                audience = JSONObject().put("kind", "denied").put("reason", reason)
            ))) }
            val card = fake.cards().single()
            assertFalse(card.publish!!.audience.canConfirm)
            assertIssueFailure { fake.api.decide(card, ConfirmationDecision.ConfirmPluginPublish()) }
            assertEquals(0, fake.reads)
            fake.api.decide(card, ConfirmationDecision.CancelPluginPublish)
            assertEquals(false, fake.writes.single().getBoolean("confirmed"))
        }
        for (reason in listOf("locked", "legacyRoles")) {
            val fake = Fake().also { it.live = rows(item(publishRequest(
                audience = JSONObject().put("kind", "blocked").put("reason", reason)
            ))) }
            val card = fake.cards().single()
            assertFalse(card.publish!!.audience.canConfirm)
            assertIssueFailure { fake.api.decide(card, ConfirmationDecision.ConfirmPluginPublish()) }
            assertEquals(0, fake.reads)
            fake.api.decide(card, ConfirmationDecision.CancelPluginPublish)
            assertEquals(false, fake.writes.single().getBoolean("confirmed"))
        }
        for (badAudience in listOf(
            JSONObject().put("kind", "locked").put("extra", true),
            JSONObject().put("kind", "blocked").put("reason", "other"),
            JSONObject().put("kind", "denied").put("reason", "other"),
            JSONObject().put("kind", "other"),
            JSONObject().put("kind", "editable")
        )) {
            val fake = Fake().also { it.live = rows(item(publishRequest(audience = badAudience))) }
            assertTrue(fake.cards().isEmpty())
        }
        val badFacts = Fake().also { it.live = rows(item(publishRequest(facts = facts().put("extra", true)))) }
        assertTrue(badFacts.cards().isEmpty())
    }

    @Test fun pluginPublishEditableNeverExpandsAndBlocksUnresolvedOrLimitedAudiences() = runTest {
        val all = Fake().also { it.live = rows(item(publishRequest(audience = editableAudience()))) }
        val allCard = all.cards().single()
        val editableAll = allCard.publish!!.audience as PublishAudience.Editable
        assertEquals(PublishVisibility.All, editableAll.selection)
        assertTrue(editableAll.canConfirm)
        assertIssueFailure { all.api.decide(allCard, ConfirmationDecision.ConfirmPluginPublish(null)) }
        assertIssueFailure { all.api.decide(allCard, ConfirmationDecision.ConfirmPluginPublish(PublishVisibility.MatchAny())) }
        assertEquals(0, all.reads)
        all.api.decide(allCard, ConfirmationDecision.ConfirmPluginPublish(PublishVisibility.All))
        val allWrite = all.writes.single()
        assertEquals("all", allWrite.getJSONObject("visibilityAudience").getString("type"))
        assertEquals(true, allWrite.getBoolean("confirmed"))

        val specified = JSONObject().put("type", "matchAny")
            .put("departmentIds", JSONArray().put("dept-1"))
            .put("membershipIds", JSONArray().put("member-1"))
            .put("emails", JSONArray().put("member@example.invalid"))
            .put("roles", JSONArray().put("admin"))
        val selected = Fake().also {
            it.live = rows(item(publishRequest(audience = editableAudience(initial = specified))))
        }
        val selectedCard = selected.cards().single()
        val selectedAudience = selectedCard.publish!!.audience as PublishAudience.Editable
        val selection = selectedAudience.selection as PublishVisibility.MatchAny
        assertEquals(listOf("dept-1"), selection.departmentIds)
        assertEquals(listOf("member-1"), selection.membershipIds)
        assertEquals("Member One", selectedAudience.members.single().displayName)
        assertIssueFailure { selected.api.decide(
            selectedCard, ConfirmationDecision.ConfirmPluginPublish(PublishVisibility.All)
        ) }
        assertIssueFailure { selected.api.decide(
            selectedCard, ConfirmationDecision.ConfirmPluginPublish(PublishVisibility.MatchAny(membershipIds = listOf("member-1")))
        ) }
        assertEquals(0, selected.reads)
        selected.api.decide(selectedCard, ConfirmationDecision.ConfirmPluginPublish(selection))
        val selectedWrite = selected.writes.single().getJSONObject("visibilityAudience")
        assertEquals("matchAny", selectedWrite.getString("type"))
        assertEquals("dept-1", selectedWrite.getJSONArray("departmentIds").getString(0))
        assertEquals("member-1", selectedWrite.getJSONArray("membershipIds").getString(0))
        assertEquals("member@example.invalid", selectedWrite.getJSONArray("emails").getString(0))
        assertEquals("admin", selectedWrite.getJSONArray("roles").getString(0))

        val empty = Fake().also { it.live = rows(item(publishRequest(
            audience = editableAudience(initial = JSONObject().put("type", "matchAny"))
        ))) }
        val emptyCard = empty.cards().single()
        val emptyAudience = emptyCard.publish!!.audience as PublishAudience.Editable
        assertEquals(null, emptyAudience.selection)
        assertFalse(emptyAudience.canConfirm)
        assertIssueFailure { empty.api.decide(emptyCard, ConfirmationDecision.ConfirmPluginPublish(null)) }
        assertEquals(0, empty.reads)
        empty.api.decide(emptyCard, ConfirmationDecision.CancelPluginPublish)

        val unresolved = Fake().also { it.live = rows(item(publishRequest(
            audience = editableAudience(
                unresolved = JSONArray().put(JSONObject()
                    .put("kind", "member").put("text", "Missing Person").put("reason", "not_found"))
            )
        ))) }
        val unresolvedCard = unresolved.cards().single()
        val unresolvedAudience = unresolvedCard.publish!!.audience as PublishAudience.Editable
        assertFalse(unresolvedAudience.canConfirm)
        assertEquals("Missing Person", unresolvedAudience.unresolved.single().text)
        assertIssueFailure { unresolved.api.decide(
            unresolvedCard, ConfirmationDecision.ConfirmPluginPublish(unresolvedAudience.selection)
        ) }
        assertEquals(0, unresolved.reads)

        val tooMany = JSONArray().also { array -> repeat(MAX_VISIBILITY_ITEMS_TEST + 1) { array.put("dept-$it") } }
        val limited = Fake().also { it.live = rows(item(publishRequest(
            audience = editableAudience(initial = JSONObject().put("type", "matchAny").put("departmentIds", tooMany))
        ))) }
        val limitedAudience = limited.cards().single().publish!!.audience as PublishAudience.Editable
        assertEquals(PublishLimit.TOO_MANY, limitedAudience.limit)
        assertFalse(limitedAudience.canConfirm)

        for (badAudience in listOf(
            editableAudience(write = JSONObject().put("expectedVisibilityRevision", "rev-1")),
            editableAudience(write = JSONObject().put("expectedVisibilityRevision", "rev-1").put("explicit", "no")),
            editableAudience(initial = JSONObject().put("type", "all").put("roles", JSONArray())),
            editableAudience(members = JSONArray().put(JSONObject().put("membershipId", "member-1").put("extra", true))),
            editableAudience(unresolved = JSONArray().put(JSONObject()
                .put("kind", "member").put("text", "x").put("reason", "unknown"))),
            editableAudience().put("extra", true)
        )) {
            val fake = Fake().also { it.live = rows(item(publishRequest(audience = badAudience))) }
            assertTrue(fake.cards().isEmpty())
        }
    }

    private companion object {
        const val MAX_VISIBILITY_ITEMS_TEST = 200
    }

    @Test fun phoneDiagnosticsOnlySupportsExplicitDeclineAndNeverUploads() = runTest {
        val fake = Fake().also { it.live = rows(item(diagnosticsRequest())) }
        val card = fake.cards().single()
        assertEquals("phone_diagnostics", card.kind)
        assertEquals("Capture a connection issue after reproducing it", card.diagnostics!!.purpose)
        assertEquals("Studio Mac", card.diagnostics!!.computerName)
        assertEquals(4L, card.diagnostics!!.revision)
        val badDecisions = listOf(
            ConfirmationDecision.CancelIssue,
            ConfirmationDecision.ConfirmIssue("T", "B", IssueType.BUG, IssueIdentity("platform", "cindy-bot"), "Name"),
            ConfirmationDecision.CancelPluginPublish,
            ConfirmationDecision.ConfirmPluginPublish()
        )
        for (decision in badDecisions) {
            assertIssueFailure { fake.api.decide(card, decision) }
        }
        assertEquals(0, fake.reads)
        assertTrue(fake.writes.isEmpty())
        fake.api.decide(card, ConfirmationDecision.DeclinePhoneDiagnostics)
        val write = fake.writes.single()
        assertEquals(2, write.length())
        assertEquals("phone_diagnostics", write.getString("kind"))
        assertEquals("declined", write.getString("action"))
        assertFalse(write.toString().contains("uploaded"))
        assertFalse(write.toString().contains("capture"))

        val invalid = listOf(
            diagnosticsRequest().apply { remove("purpose") },
            diagnosticsRequest().put("purpose", " "),
            diagnosticsRequest().put("purpose", "x".repeat(401)),
            diagnosticsRequest().put("purpose", "bad\u202Etext"),
            diagnosticsRequest().put("purpose", "password: fixture"),
            diagnosticsRequest().put("computerName", ""),
            diagnosticsRequest().put("computerName", "x".repeat(201)),
            diagnosticsRequest().put("computerName", "a\nb"),
            diagnosticsRequest().put("revision", -1),
            diagnosticsRequest().put("revision", 1.5),
            diagnosticsRequest().put("revision", "4"),
            diagnosticsRequest().put("revision", 9007199254740992L),
            diagnosticsRequest().put("extra", true),
            diagnosticsRequest().put("remoteConfirmSupported", true)
        )
        for (request in invalid) {
            val bad = Fake().also { it.live = rows(item(request)) }
            assertTrue(bad.cards().isEmpty())
        }
    }

    @Test fun scopeIdentityDuplicateAndDeviceRulesRejectForeignOrForgedCards() = runTest {
        for (device in listOf(null, "", "share:test", "[shared]", "a".repeat(129), "pc\n")) {
            val fake = Fake(device)
            fake.live = rows(item(issueRequest()))
            assertTrue(fake.cards().isEmpty())
        }
        val fake = Fake()
        for (request in listOf(
            issueRequest().put("sessionId", "other"),
            issueRequest().put("deviceId", "other"),
            issueRequest().put("agentDeviceId", "other"),
            issueRequest().put("requestId", "bad id"),
            issueRequest().put("expiresAt", 1),
            issueRequest().put("expired", true),
            issueRequest().put("dismissed", true),
            issueRequest().put("withdrawalReason", "gone"),
            issueRequest().put("resolvedAt", 10),
            issueRequest().put("metadata", JSONObject().put("sessionId", "other"))
        )) {
            fake.live = rows(item(request))
            assertTrue(fake.cards().isEmpty())
        }
        fake.live = rows(item(issueRequest().put("deviceId", "pc").put("sessionId", "s")))
        assertTrue(fake.cards().size == 1)
        assertTrue(fake.api.snapshot("other", fake.live).isEmpty())

        val duplicate = Fake().also {
            it.live = rows(item(issueRequest("dup")), item(diagnosticsRequest("dup")))
        }
        assertTrue(duplicate.cards().isEmpty())
        val duplicateSame = Fake().also {
            it.live = rows(item(issueRequest("dup")), item(issueRequest("dup")))
        }
        assertTrue(duplicateSame.cards().isEmpty())
        val invalidId = Fake().also { it.live = rows(item(issueRequest("bad id"))) }
        assertTrue(invalidId.cards().isEmpty())
        val proto = Fake().also { it.live = rows(item(issueRequest("prototype"))) }
        assertTrue(proto.cards().isEmpty())

        val invalidated = Fake().also { it.live = rows(item(issueRequest())) }
        val card = invalidated.cards().single()
        invalidated.api.invalidate("issue-1")
        assertTrue(invalidated.cards().isEmpty())
        assertTrue(runCatching { invalidated.api.decide(card, ConfirmationDecision.CancelIssue) }.isFailure)
        val reset = Fake().also { it.live = rows(item(issueRequest())) }
        val before = reset.cards().single()
        reset.api.invalidate()
        val after = reset.cards().single()
        assertNotSame(before, after)
        assertTrue(runCatching { reset.api.decide(before, ConfirmationDecision.CancelIssue) }.isFailure)
    }

    @Test fun equivalentLiveRowsWithDifferentKeyOrderStillRecheckAndNoErrorEchoesPayload() = runTest {
        val fake = Fake()
        val request = issueRequest()
        fake.live = rows(item(request))
        val card = fake.cards().single()
        val reordered = JSONObject()
            .put("submissionIdentity", JSONObject().put("login", "cindy-bot").put("kind", "platform"))
            .put("suggestedPublicName", "Tester")
            .put("githubUserIdentity", JSONObject().put("login", "octo-user").put("kind", "github-user"))
            .put("env", JSONObject().apply {
                for (key in request.getJSONObject("env").keys().asSequence().toList().reversed()) {
                    put(key, request.getJSONObject("env").opt(key))
                }
            })
            .put("draft", JSONObject()
                .put("type", "bug")
                .put("body", "Steps\n## 相关日志")
                .put("title", "Fix login"))
            .put("remoteConfirmSupported", true)
            .put("requestId", "issue-1")
            .put("kind", "issue_confirm")
        fake.live = rows(JSONObject().put("request", reordered))
        fake.api.decide(card, ConfirmationDecision.CancelIssue)
        assertEquals(1, fake.writes.size)

        val bad = Fake()
        val raw = issueRequest().put("draft", JSONObject()
            .put("title", "SECRET-MARKER").put("body", "BODY-MARKER").put("type", "bug"))
        bad.live = rows(item(raw))
        val badCard = bad.cards().single()
        bad.live = JSONArray()
        val error = runCatching { bad.api.decide(badCard, ConfirmationDecision.CancelIssue) }.exceptionOrNull()
        assertTrue(error is ConfirmationIssue)
        assertFalse(error!!.message.orEmpty().contains("SECRET-MARKER"))
        assertFalse(error.message.orEmpty().contains("BODY-MARKER"))
        assertFalse(error.toString().contains("SECRET-MARKER"))
    }

    @Test fun expirationAtDecisionAndStaleReceiptsDoNotWrite() = runTest {
        val fake = Fake().also { it.live = rows(item(issueRequest())) }
        val card = fake.cards().single()
        // Same-ID changed data revokes the old card before any write.
        fake.live = rows(item(issueRequest().put("draft", JSONObject()
            .put("title", "Changed").put("body", "Changed").put("type", "bug"))))
        assertIssueFailure { fake.api.decide(card, ConfirmationDecision.CancelIssue) }
        assertEquals(0, fake.writes.size)

        val expiring = Fake().also {
            it.live = rows(item(issueRequest().put("expiresAt", System.currentTimeMillis() + 25)))
        }
        val expiringCard = expiring.cards().single()
        Thread.sleep(45)
        assertIssueFailure { expiring.api.decide(expiringCard, ConfirmationDecision.CancelIssue) }
        assertTrue(expiring.writes.isEmpty())
        assertEquals(0, expiring.reads)
    }
}
