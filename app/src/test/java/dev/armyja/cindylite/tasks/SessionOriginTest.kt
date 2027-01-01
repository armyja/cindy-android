package dev.armyja.cindylite.tasks

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionOriginTest {
    private fun sourceMeta(origin: JSONObject) = JSONObject().put("origin", origin)

    private fun messageRow(meta: JSONObject?, clientId: String = "client-1") = JSONObject()
        .put("id", "message-1")
        .put("role", "user")
        .put("clientId", clientId)
        .put("createdAt", 1234)
        .put("content", JSONObject().put("text", "原始正文"))
        .apply { if (meta != null) put("agentMeta", meta) }

    @Test fun structuredSessionOriginReadsFieldsAndNestedGroupsWithoutChangingIdentity() {
        val origin = JSONObject()
            .put("kind", "session")
            .put("senderSessionId", " device-a::session-b ")
            .put("senderMessageClientId", " client-message-1 ")
            .put("senderSessionTitle", " 任务  标题 ")
            .put("senderBotId", " bot-1 ")
            .put("senderBotName", " 小安 ")
            .put("groupRequest", JSONObject()
                .put("groupId", "group-1")
                .put("groupName", "群聊")
                .put("speakerId", "speaker-1")
                .put("speakerName", "发言人")
                .put("messageId", "group-message-1")
                .put("threadRootId", "group-thread-1")
                .put("replyAsTeammate", true))
            .put("groupThread", JSONObject()
                .put("groupId", "group-2")
                .put("speakerId", "speaker-2")
                .put("replyAsTeammate", true))
        val meta = sourceMeta(origin)
        val message = requireNotNull(messageRow(meta).message())
        assertEquals("message-1", message.id)
        assertEquals("client-1", message.clientId)
        assertEquals("原始正文", message.text)
        assertEquals("session", message.role)
        assertFalse(message.canEdit)
        assertFalse(message.canFork)
        val parsed = requireNotNull(message.sessionOrigin)
        assertEquals("device-a::session-b", parsed.senderSessionId)
        assertEquals("client-message-1", parsed.senderMessageClientId)
        assertEquals("任务 标题", parsed.senderSessionTitle)
        assertEquals("bot-1", parsed.senderBotId)
        assertEquals("小安", parsed.senderBotName)
        assertEquals("group-1", parsed.groupRequest?.groupId)
        assertEquals("群聊", parsed.groupRequest?.groupName)
        assertEquals("speaker-1", parsed.groupRequest?.speakerId)
        assertEquals("发言人", parsed.groupRequest?.speakerName)
        assertEquals("group-message-1", parsed.groupRequest?.messageId)
        assertEquals("group-thread-1", parsed.groupRequest?.threadRootId)
        assertFalse(parsed.groupRequest?.replyAsTeammate == true)
        assertEquals("group-2", parsed.groupThread?.groupId)
        assertEquals("speaker-2", parsed.groupThread?.speakerId)
        assertTrue(parsed.groupThread?.replyAsTeammate == true)
        val target = requireNotNull(parsed.target())
        assertEquals("device-a", target.deviceId)
        assertEquals("session-b", target.sessionId)
        assertFalse(parsed.mirrorBuddy)
    }

    @Test fun incompleteSessionMarkerStillProducesSessionRoleButNeverOwnInput() {
        val missing = requireNotNull(messageRow(sourceMeta(JSONObject().put("kind", "session"))).message())
        assertEquals("session", missing.role)
        assertNotNull(missing.sessionOrigin)
        assertNull(missing.sessionOrigin?.senderSessionId)
        assertFalse(missing.canEdit)
        assertFalse(missing.canFork)
        assertEquals("client-1", missing.clientId)

        val ordinary = requireNotNull(messageRow(null).message())
        assertEquals("user", ordinary.role)
        assertNull(ordinary.sessionOrigin)
        assertTrue(ordinary.canEdit)
        assertTrue(ordinary.canFork)

        val desktop = requireNotNull(messageRow(sourceMeta(JSONObject().put("kind", "desktop"))).message())
        assertEquals("user", desktop.role)
        assertNull(desktop.sessionOrigin)
        assertTrue(desktop.canFork)

        val assistant = JSONObject().put("id", "a1").put("role", "assistant")
            .put("content", "助手正文").put("agentMeta", sourceMeta(JSONObject().put("kind", "session")))
            .message()!!
        assertEquals("assistant", assistant.role)
        assertNull(assistant.sessionOrigin)
    }

    @Test fun originFieldSanitizationDropsInvalidValuesAndKeepsFallbackSession() {
        val origin = JSONObject()
            .put("kind", "session")
            .put("senderSessionId", "device::session")
            .put("senderMessageClientId", "bad client")
            .put("senderSessionTitle", "  标题\n换行  ")
            .put("senderBotId", 123)
            .put("senderBotName", "没有 ID 的伙伴名")
            .put("senderInfo", "unused")
        val parsed = requireNotNull(sourceMeta(origin).sessionOrigin())
        assertEquals("device::session", parsed.senderSessionId)
        assertNull(parsed.senderMessageClientId)
        assertEquals("标题 换行", parsed.senderSessionTitle)
        assertNull(parsed.senderBotId)
        assertNull(parsed.senderBotName)
        assertNull(parsed.groupRequest)
        assertTrue(parsed.target()?.deviceId == "device" && parsed.target()?.sessionId == "session")

        val long = "x".repeat(81)
        val truncated = requireNotNull(sourceMeta(JSONObject().put("kind", "session")
            .put("senderBotId", "bot").put("senderBotName", long)).sessionOrigin())
        assertEquals(80, truncated.senderBotName?.length)
        assertTrue(requireNotNull(truncated.senderBotName).endsWith("…"))
        val quoted = requireNotNull(sourceMeta(JSONObject().put("kind", "session")
            .put("senderBotId", "bot").put("senderBotName", " 「小安」 ")).sessionOrigin())
        assertEquals("\"小安\"", quoted.senderBotName)

        val huge = "x".repeat(100_000)
        val bounded = requireNotNull(sourceMeta(JSONObject().put("kind", "session")
            .put("senderBotId", "bot").put("senderBotName", huge)).sessionOrigin())
        assertEquals(80, bounded.senderBotName?.length)
        assertEquals("x".repeat(79) + "…", bounded.senderBotName)
        val boundedTitle = requireNotNull(sourceMeta(JSONObject().put("kind", "session")
            .put("senderSessionTitle", "  标题" + huge)).sessionOrigin())
        assertEquals(80, boundedTitle.senderSessionTitle?.length)

        val badGroup = requireNotNull(sourceMeta(JSONObject().put("kind", "session")
            .put("groupRequest", JSONObject().put("groupId", "../group").put("speakerId", "speaker"))
            .put("groupThread", JSONObject().put("groupId", "group").put("speakerId", "bad speaker")))
            .sessionOrigin())
        assertNull(badGroup.groupRequest)
        assertNull(badGroup.groupThread)
    }

    @Test fun safeTargetSplitRejectsMalformedDeviceAndSessionIds() {
        val local = requireNotNull(parseSessionOriginTarget(" session-1 "))
        assertNull(local.deviceId)
        assertEquals("session-1", local.sessionId)
        val remote = requireNotNull(parseSessionOriginTarget(" device-1::session-2 "))
        assertEquals("device-1", remote.deviceId)
        assertEquals("session-2", remote.sessionId)
        for (bad in listOf(
            null, "", "   ", "\n", "\tdevice::session", "device::session\n",
            "::session", "device::", "device::session::extra", "a:::b", "a::::b",
            "device::bad id", "bad device::session", "device::\u0000id", "device::\u202Eid",
            "device::id\u2066", "device::../secret", "../device::session", "device/session",
            "device\\session", "x".repeat(513), "device::" + "s".repeat(512)
        )) {
            assertNull(bad, parseSessionOriginTarget(bad))
        }
        assertNull(SessionOrigin(senderSessionId = "::bad").target())
        assertNull(SessionOrigin(senderSessionId = "device::a::b").target())
    }

    @Test fun invalidExplicitSessionKeepsSessionRoleWithoutFallbackTargets() {
        for (badId in listOf("", "   ", "device::a::b", "../device::session", "device::bad id", "device::\u202Eid")) {
            val origin = JSONObject().put("kind", "session")
                .put("senderSessionId", badId)
                .put("senderMessageClientId", "client-message")
                .put("senderSessionTitle", "任务标题")
                .put("senderBotId", "bot-1")
                .put("senderBotName", "伙伴名称")
                .put("groupRequest", JSONObject().put("groupId", "group-1").put("speakerId", "speaker-1"))
                .put("groupThread", JSONObject().put("groupId", "group-2").put("speakerId", "speaker-2"))
            val message = requireNotNull(messageRow(sourceMeta(origin)).message())
            assertEquals("session", message.role)
            assertFalse(message.canEdit)
            assertFalse(message.canFork)
            val parsed = requireNotNull(message.sessionOrigin)
            assertNull(parsed.senderSessionId)
            assertNull(parsed.senderBotId)
            assertNull(parsed.senderMessageClientId)
            assertNull(parsed.groupRequest)
            assertNull(parsed.groupThread)
            assertNull(parsed.target())
            assertEquals("任务标题", parsed.senderSessionTitle)
            assertEquals("伙伴名称", parsed.senderBotName)
        }
    }

    @Test fun mirrorPrefixParsesOnlyPartnerAndTaskFormsAndStripsOnlyOneWrapperLine() {
        val partner = requireNotNull(parseMirrorSessionMessage("〔来自伙伴「Cindy 管家」〕\n伙伴正文\n第二行"))
        assertEquals("Cindy 管家", partner.origin.senderBotName)
        assertTrue(partner.origin.mirrorBuddy)
        assertEquals("伙伴正文\n第二行", partner.text)
        val task = requireNotNull(parseMirrorSessionMessage("〔来自任务「DeviceHub 自动网络发现」〕\r\n任务正文"))
        assertEquals("DeviceHub 自动网络发现", task.origin.senderSessionTitle)
        assertFalse(task.origin.mirrorBuddy)
        assertEquals("任务正文", task.text)
        val unnamedPartner = requireNotNull(parseMirrorSessionMessage("〔来自伙伴〕\n正文"))
        assertNull(unnamedPartner.origin.senderBotName)
        assertTrue(unnamedPartner.origin.mirrorBuddy)
        assertEquals("正文", unnamedPartner.text)
        val unnamedTask = requireNotNull(parseMirrorSessionMessage("〔来自任务〕\n正文"))
        assertNull(unnamedTask.origin.senderSessionTitle)
        assertFalse(unnamedTask.origin.mirrorBuddy)
        assertEquals("正文", unnamedTask.text)
        val leadingNewline = requireNotNull(parseMirrorSessionMessage("〔来自伙伴「X」〕\n\n正文"))
        assertEquals("\n正文", leadingNewline.text)
        // Only the first wrapper line is stripped; later marker-like text belongs to the body.
        val nestedMarker = requireNotNull(parseMirrorSessionMessage("〔来自伙伴「X」〕\n正文\n〔来自任务〕"))
        assertEquals("X", nestedMarker.origin.senderBotName)
        assertTrue(nestedMarker.origin.mirrorBuddy)
        assertEquals("正文\n〔来自任务〕", nestedMarker.text)

        for (bad in listOf(
            "来自伙伴「X」\n正文",
            " 〔来自伙伴「X」〕\n正文",
            "〔来自伙伴「X」〕正文",
            "〔来自伙伴「X」〕",
            "〔来自伙伴「X」〕\n",
            "〔来自伙伴「X」〕\n   \n",
            "〔来自伙伴〕",
            "〔来自任务〕",
            "〔来自插件「X」〕\n正文",
            "〔来自伙伴「未闭合〕\n正文",
            "〔来自伙伴「" + "x".repeat(81) + "」〕\n正文"
        )) {
            assertNull(bad, parseMirrorSessionMessage(bad))
        }
    }

    @Test fun mirrorPrefixRequiresTrustedImportedDirectHumanOwnRow() {
        val text = "〔来自伙伴「Cindy 管家」〕\n伙伴来信"
        val parsed = requireNotNull(trustedMirrorSessionMessage(text, imported = true, mine = true, kind = "human", direct = true))
        assertEquals("Cindy 管家", parsed.origin.senderBotName)
        assertEquals("伙伴来信", parsed.text)
        assertNull(trustedMirrorSessionMessage(text, imported = false, mine = true, kind = "human", direct = true))
        assertNull(trustedMirrorSessionMessage(text, imported = true, mine = true, kind = "human", direct = false))
        assertNull(trustedMirrorSessionMessage(text, imported = true, mine = false, kind = "human", direct = true))
        assertNull(trustedMirrorSessionMessage(text, imported = true, mine = true, kind = "bot", direct = true))
    }
}
