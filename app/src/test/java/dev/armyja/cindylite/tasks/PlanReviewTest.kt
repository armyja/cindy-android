package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanReviewTest : LocalizedTest() {
    private val plan = " # Plan\n\n1. Review\n2. Test\n"
    private fun request() = JSONObject().put("kind", "plan_review").put("requestId", "review")
        .put("toolUseId", "call").put("plan", plan)
    private fun item(raw: JSONObject = request()) = JSONObject().put("request", raw).put("persistId", "history")

    private inner class Fake : TaskRpc {
        var live = JSONArray().put(item())
        var active = true
        var reads = 0
        val writes = mutableListOf<JSONObject>()
        var read: () -> Unit = {}
        var result: () -> Any? = { JSONObject().put("accepted", true) }
        val api = PlanReviews(this, "pc") { active }
        fun cards() = api.snapshot("s", live)
        override suspend fun invoke(channel: String, args: JSONArray): Any? = when (channel) {
            "maker:get-pending-interactions" -> {
                assertEquals("""["s"]""", args.toString())
                reads++
                read()
                live
            }
            "maker:resolve-interaction" -> {
                assertEquals(2, args.length())
                assertEquals("review", args.getString(0))
                writes.add(args.getJSONObject(1))
                result()
            }
            else -> error("Unexpected RPC")
        }
    }

    @Test fun onlyAnExplicitDecisionSendsOriginalPlanOrFeedbackWithNoPermissionChanges() = runTest {
        for (accept in listOf(true, false)) {
            val f = Fake()
            val card = f.cards().single()
            assertSame(card, f.cards().single())
            assertEquals(plan, card.plan)
            assertTrue(card.canAccept && card.canRequestChanges)
            assertTrue(f.writes.isEmpty())
            assertEquals(0, f.reads)
            f.api.decide(card, accept, if (accept) "" else "  Add tests  ")
            val decision = f.writes.single()
            assertEquals(3, decision.length())
            assertEquals("plan_review", decision.getString("kind"))
            assertEquals(if (accept) "allow" else "deny", decision.getString("behavior"))
            if (accept) assertEquals(plan, decision.getString("editedPlan"))
            else assertEquals("Add tests", decision.getString("reason"))
            assertEquals(1, f.reads)
            assertTrue(f.cards().isEmpty())
        }
    }

    @Test fun changesIncompleteContentAndUnknownPermissionsCannotAuthorizeExecution() = runTest {
        for (raw in listOf(request().put("permissionMode", "auto"), request().put("truncated", true),
            request().put("plan", "a".repeat(64001)), request().put("plan", "test\u202E"),
            request().put("metadata", JSONObject().put("requiresEscalation", true)))) {
            val f = Fake()
            f.live = JSONArray().put(item(raw))
            val card = f.cards().single()
            assertFalse(card.canAccept || card.canRequestChanges)
            assertTrue(runCatching { f.api.decide(card, true, "") }.isFailure)
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun expiredAmbiguousAndForeignRequestsNeverCreateActionableCards() {
        val f = Fake()
        for (raw in listOf(request().put("expiresAt", 1), request().put("expired", true),
            request().put("kind", "permission"), request().put("requestId", " "),
            request().put("sessionId", "other"), request().put("deviceId", "other"))) {
            assertTrue(f.api.snapshot("s", JSONArray().put(item(raw))).isEmpty())
        }
        assertTrue(f.api.snapshot("s", JSONArray().put(item()).put(item())).isEmpty())
        assertTrue(f.api.snapshot("other", JSONArray().put(item())).isEmpty())
    }

    @Test fun noDismissalOrEditedPlanCanBeSubmittedAsFeedback() = runTest {
        val f = Fake()
        val card = f.cards().single()
        for (feedback in listOf(" ", "user_rejected", "x".repeat(4001), "a\u202Eb")) {
            assertTrue(runCatching { f.api.decide(card, false, feedback) }.isFailure)
        }
        assertTrue(runCatching { f.api.decide(card, true, "revised plan") }.isFailure)
        assertTrue(runCatching { f.api.decide(card.copy(plan = "change"), true, "") }.isFailure)
        assertTrue(runCatching { f.api.decide(Fake().cards().single(), true, "") }.isFailure)
        assertEquals(0, f.reads)
        assertTrue(f.writes.isEmpty())
    }

    @Test fun preflightRechecksExactScopeAndContentAndRespectsCancellation() = runTest {
        for (replacement in listOf(JSONArray(), JSONArray().put(item()).put(item()),
            JSONArray().put(item().put("persistId", "different")),
            JSONArray().put(item(request().put("plan", "different"))),
            JSONArray().put(item(request().put("toolUseId", "different"))),
            JSONArray().put(item(request().put("deviceId", "other"))))) {
            val f = Fake()
            val card = f.cards().single()
            f.live = replacement
            assertTrue(runCatching { f.api.decide(card, true, "") }.isFailure)
            assertTrue(f.writes.isEmpty())
        }
        for (action in 0..2) {
            val f = Fake()
            val card = f.cards().single()
            f.read = {
                when (action) {
                    0 -> f.active = false
                    1 -> f.api.invalidate("review")
                    else -> throw CancellationException()
                }
            }
            assertTrue(runCatching { f.api.decide(card, true, "") }.isFailure)
            assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun lostRejectedAndMisdirectedReceiptsNeverRepeatAnApproval() = runTest {
        for (reply in listOf(null, LinkError("TIMEOUT"), JSONObject().put("accepted", false),
            JSONObject().put("accepted", true).put("requestId", "other"))) {
            val f = Fake()
            val card = f.cards().single()
            f.result = { if (reply is LinkError) throw reply else reply }
            repeat(2) { assertTrue(runCatching { f.api.decide(card, true, "") }.isFailure) }
            assertEquals(1, f.writes.size)
        }
    }
}
