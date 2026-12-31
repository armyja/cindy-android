package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SetupInfoTest : LocalizedTest() {
    private fun card(request: JSONObject) = JSONObject().put("request", request)
    private fun handoff(phase: String) = JSONObject().put("kind", "input_handoff")
        .put("requestId", "request").put("phase", phase).put("revision", 1)

    @Test fun setupProgressUsesOnlyKnownActionsAndGroupsAlternativeSteps() {
        val data = JSONArray("""[{"request":{
            "requestId":"setup","kind":"plugin_setup","revision":5,
            "ghost":{"name":"Cindy Chrome (公开市场)","iconDataUrl":"data:image/png;base64,dummy"},
            "steps":[
                {"groupId":"auth","groupMode":"any_of","phase":"satisfied","action":{"kind":"oauth_connect"}},
                {"groupId":"auth","groupMode":"any_of","phase":"pending","action":{"kind":"inline_form"}},
                {"title":"https://example.invalid","phase":"verifying","action":{"kind":"open_plugin_settings"}},
                {"title":"Private","phase":"unknown","action":{"kind":"unexpected"}}
            ]
        }}]""")
        val info = setupInfos("task", data).single()
        assertEquals("Cindy Chrome (公开市场)", info.name)
        assertEquals(1, info.completed)
        assertEquals(listOf(
            SetupStep(SetupAction.CHOICE, SetupPhase.DONE),
            SetupStep(SetupAction.SETTINGS, SetupPhase.VERIFYING),
            SetupStep(SetupAction.OTHER, SetupPhase.UNKNOWN)
        ), info.steps)
        assertEquals("SetupInfo(redacted)", info.toString())
    }

    @Test fun handoffExposesOnlyPhaseAndNumericStep() {
        val request = handoff("ready").put("purpose", "Private")
            .put("deviceCode", JSONObject().put("code", "EXAMPLE"))
            .put("controls", JSONArray("""[{"contentType":"password","label":"Hidden","value":"Private"}]"""))
            .put("stepNumber", 3).put("picture", true).put("qr", "scan")
        val info = setupInfos("task", JSONArray().put(card(request))).single()
        assertEquals(SetupInfo("task", "request", "input_handoff", phase = SetupPhase.PENDING, stepNumber = 3), info)
    }

    @Test fun skipsWrongSessionsDuplicateIdsExpiredAndFinishedRequests() {
        for (phase in listOf("expired", "succeeded", "failed", "cancelled", "unknown")) {
            assertTrue(setupInfos("task", JSONArray().put(card(handoff(phase)))).isEmpty())
        }
        val active = card(handoff("working"))
        for (row in listOf(
            card(handoff("ready").put("terminal", true)),
            card(handoff("ready").put("sessionId", "foreign")),
            card(handoff("ready").put("kind", "permission")),
            card(handoff("ready").put("expiresAt", 1)),
            card(handoff("ready")).put("retainedDraft", true)
        )) assertTrue(setupInfos("task", JSONArray().put(row)).isEmpty())
        assertTrue(setupInfos("task", JSONArray().put(active).put(active)).isEmpty())
    }

    @Test fun sensitiveOrLinkedNamesNeverBecomeCardText() {
        for (name in listOf("https://example.invalid", "code 123456", "ABCD-EFGH", "Token abc",
            "owner@example.invalid", "go\nthere", "data:image/png", "插件密钥")) {
            assertNull(setupName(name))
        }
        assertEquals("工作电脑", setupName("工作电脑"))
    }
}
