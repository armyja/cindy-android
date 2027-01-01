package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SetupInteractionsTest : LocalizedTest() {
    private fun plugin() = JSONObject("""{
        "kind":"plugin_setup","requestId":"req","revision":0,
        "ghost":{"id":"editor","name":"Editor"},
        "steps":[{"phase":"pending","action":{"id":"connect","kind":"oauth_connect"}}]
    }""")

    private fun handoff(phase: String = "ready") = JSONObject("""{
        "kind":"input_handoff","requestId":"req","revision":7,"phase":"$phase",
        "purpose":"Fill a form","source":{"app":"Editor"},"stepNumber":1,
        "controls":[{"id":"field","kind":"text","label":"Title","contentType":"text"}]
    }""")

    private fun rows(request: JSONObject) = JSONArray().put(JSONObject().put("sessionId", "task").put("request", request))

    private inner class Fake(request: JSONObject, device: String? = "pc") : TaskRpc {
        var active = true
        val api = SetupInteractions(this, device) { active }
        var live = rows(request)
        var read: () -> Unit = {}
        var reads = 0
        val writes = mutableListOf<JSONObject>()
        var receipt: () -> Any? = { JSONObject().put("accepted", true) }

        fun cards() = api.snapshot("task", live)

        override suspend fun invoke(channel: String, args: JSONArray): Any? = when (channel) {
            "maker:get-pending-interactions" -> {
                assertEquals("""["task"]""", args.toString())
                reads++
                read()
                live
            }
            "maker:resolve-interaction" -> {
                assertEquals(2, args.length())
                assertEquals("req", args.getString(0))
                writes.add(args.getJSONObject(1))
                receipt()
            }
            else -> error("Unexpected RPC")
        }
    }

    @Test fun cancellingPluginSetupNeverRunsAnActionOrSendsFormDetails() = runTest {
        val f = Fake(plugin().put("intro", "https://example.invalid").put("remoteOauth", true))
        val card = f.cards().single()
        assertSame(card, f.cards().single())
        assertEquals(listOf(SetupDecision.CANCEL), card.decisions)
        assertEquals(0, f.reads)
        assertTrue(f.writes.isEmpty())
        f.api.decide(card, SetupDecision.CANCEL)
        val write = f.writes.single()
        assertEquals(1, f.reads)
        assertEquals(3, write.length())
        assertEquals("plugin_setup", write.getString("kind"))
        assertEquals("cancel", write.getString("action"))
        assertEquals(0L, write.getLong("expectedRevision"))
        assertTrue(f.cards().single().decisions.isEmpty())
    }

    @Test fun plainHandoffsCanBeSkippedButNeverCompleted() = runTest {
        for (phase in listOf("reading", "ready", "working")) {
            val f = Fake(handoff(phase))
            val card = f.cards().single()
            assertEquals(listOf(SetupDecision.SKIP), card.decisions)
            for (action in listOf(SetupDecision.CANCEL, SetupDecision.STAY))
                assertTrue(runCatching { f.api.decide(card, action) }.exceptionOrNull() is SetupIssue)
            assertEquals(0, f.reads)
            f.api.decide(card, SetupDecision.SKIP)
            val write = f.writes.single()
            assertEquals(3, write.length())
            assertEquals("input_handoff", write.getString("kind"))
            assertEquals("cancel", write.getString("action"))
            assertEquals(7L, write.getLong("expectedRevision"))
        }
    }

    @Test fun stayingOnlyPausesTheCountdownAndAllowsANewRevisionOfTheSameRequest() = runTest {
        val deadline = System.currentTimeMillis() + 60000
        val f = Fake(handoff("finishing").put("finishingUntil", deadline))
        val card = f.cards().single()
        assertEquals(deadline, card.expiresAt ?: 0L)
        assertEquals(listOf(SetupDecision.STAY), card.decisions)
        f.api.decide(card, SetupDecision.STAY)
        assertEquals("stay", f.writes.single().getString("action"))
        assertTrue(f.cards().single().decisions.isEmpty())
        f.live = rows(handoff().put("revision", 8))
        val next = f.cards().single()
        assertEquals(listOf(SetupDecision.SKIP), next.decisions)
        f.api.decide(next, SetupDecision.SKIP)
        assertEquals("cancel", f.writes.last().getString("action"))
        assertEquals(8L, f.writes.last().getLong("expectedRevision"))
        f.live = rows(handoff())
        assertTrue(f.cards().single().decisions.isEmpty())
    }

    @Test fun sensitiveUnknownExpiredOrUnsupportedRequestsAreReadOnly() {
        val invalid = listOf(
            handoff().put("holder", JSONObject().put("deviceId", "other")),
            handoff().put("command", "enter text"), handoff().put("picture", true),
            handoff().put("accountVerification", true), handoff().put("directSignIn", true),
            handoff().put("deviceCode", JSONObject()), handoff().put("qr", "scan"),
            handoff().put("agentControlled", true), handoff().put("sensitive", true),
            handoff().put("remoteDecision", "done"), handoff().put("deadlineAt", 1),
            handoff().put("source", JSONObject().put("app", "Browser").put("warning", "insecure")),
            handoff("finishing"), handoff("finishing").put("finishingUntil", 1),
            handoff().put("controls", JSONArray().put(false)), plugin().put("status", "resolved"),
            plugin().put("ghost", JSONObject().put("name", "secret")),
            plugin().put("steps", JSONArray().put(JSONObject().put("phase", "satisfied")))
        ) + listOf("password", "one-time-code", "url", "unknown").map { type ->
            handoff().apply { getJSONArray("controls").getJSONObject(0).put("contentType", type) }
        } + listOf("7", 2.5, -1, 9007199254740992L).map { plugin().put("revision", it) }
        for (request in invalid) assertTrue(Fake(request).cards().single().decisions.isEmpty())
        for (device in listOf(null, "", "share:test", "[shared]"))
            assertTrue(Fake(plugin(), device).cards().single().decisions.isEmpty())
        assertTrue(Fake(handoff().put("deviceId", "other")).cards().isEmpty())
        assertTrue(Fake(handoff().put("terminal", true)).cards().isEmpty())
    }

    @Test fun staleCopiesDuplicateRowsAndSilentTargetChangesCannotBeSent() = runTest {
        for (replacement in listOf(
            JSONArray(), rows(handoff()).put(rows(handoff()).getJSONObject(0)), rows(handoff().put("revision", 8)),
            rows(handoff().put("purpose", "Different form")), rows(handoff().put("sessionId", "other")),
            rows(handoff().put("deviceId", "other")), rows(plugin())
        )) {
            val f = Fake(handoff())
            val card = f.cards().single()
            assertTrue(runCatching { f.api.decide(card.copy(), SetupDecision.SKIP) }.exceptionOrNull() is SetupIssue)
            assertEquals(0, f.reads)
            f.live = replacement
            assertTrue(runCatching { f.api.decide(card, SetupDecision.SKIP) }.exceptionOrNull() is SetupIssue)
            assertTrue(f.writes.isEmpty())
            if (replacement.length() > 1) assertTrue(f.cards().isEmpty())
        }
    }

    @Test fun invalidationWhileCheckingTheComputerStopsTheWrite() = runTest {
        for (action in 0..3) {
            val f = Fake(plugin())
            val card = f.cards().single()
            f.read = {
                when (action) {
                    0 -> f.active = false
                    1 -> f.api.invalidate("req")
                    2 -> f.api.invalidate()
                    else -> throw CancellationException()
                }
            }
            assertTrue(runCatching { f.api.decide(card, SetupDecision.CANCEL) }.isFailure)
            assertTrue(f.writes.isEmpty())
            if (action == 1) assertTrue(f.cards().isEmpty())
        }
    }

    @Test fun missingOrMisdirectedReceiptsNeverReplayTheSameRevision() = runTest {
        for (reply in listOf(null, IOException(), JSONObject().put("accepted", false),
            JSONObject().put("accepted", true).put("deviceId", "other"), JSONObject().put("accepted", "true"),
            JSONObject().put("accepted", true).put("error", "error"))) {
            val f = Fake(plugin())
            val card = f.cards().single()
            f.receipt = { if (reply is IOException) throw reply else reply }
            repeat(2) { assertTrue(runCatching { f.api.decide(card, SetupDecision.CANCEL) }.isFailure) }
            assertTrue(f.cards().single().decisions.isEmpty())
            assertEquals(1, f.writes.size)
        }
    }
}
