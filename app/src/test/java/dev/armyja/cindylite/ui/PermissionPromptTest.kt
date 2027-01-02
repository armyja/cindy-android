package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.PermissionChoice
import dev.armyja.cindylite.tasks.TaskPermission
import dev.armyja.cindylite.tasks.MAX_AVATAR_BYTES
import dev.armyja.cindylite.tasks.PERMISSION_TOOL_GROUP_AVATAR
import dev.armyja.cindylite.tasks.PERMISSION_TOOL_PLUGIN_INSTALL
import dev.armyja.cindylite.tasks.validatedPermissionReviewUrl as permissionReviewUrl
import dev.armyja.cindylite.tasks.validatedAvatarBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class PermissionPromptTest {
    private fun permission(
        tool: String = "exec",
        risk: String? = null,
        highRisk: Boolean = false
    ) = TaskPermission(
        sessionId = "session",
        requestId = "request",
        toolName = tool,
        description = "synthetic reason",
        input = "{}",
        risk = risk,
        expiresAt = null,
        highRisk = highRisk
    )

    private fun jpegBytes(extra: ByteArray = byteArrayOf(1, 2, 3)): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + extra +
            byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    @Test fun reviewUrlAcceptsOnlyCredentialFreeHttpsWithoutControls() {
        assertEquals("https://example.test/review?item=1#notes",
            permissionReviewUrl("https://example.test/review?item=1#notes"))
        assertEquals("HTTPS://EXAMPLE.TEST/path", permissionReviewUrl("HTTPS://EXAMPLE.TEST/path"))
        for (bad in listOf(
            null, "", "http://example.test/review", "javascript:alert(1)", "file:///tmp/review",
            "data:text/html,review", "https://user:pass@example.test/review", "https://user@example.test/review",
            "https:///review", "https://example.test/review path", "https://example.test/\n",
            "https://example.test\\@evil.test/review", "https://example.test/\u202Ereview",
            "https://example.test/?%74oken=example", "https://example.test/review%0a",
            "https://example.test/" + "a".repeat(2048), "https://example.test:0/review"
        )) {
            assertNull(bad, permissionReviewUrl(bad))
        }
    }

    @Test fun reviewLinkOpenRequiresReadyUnexpiredSameCardLink() {
        val url = "https://example.test/review?item=1"
        val linked = permission().copy(reviewUrl = url)
        assertTrue(permissionReviewLinkOpenAllowed(linked, url, ready = true, expired = false))
        assertFalse(permissionReviewLinkOpenAllowed(linked, url, ready = false, expired = false))
        assertFalse(permissionReviewLinkOpenAllowed(linked, url, ready = true, expired = true))
        assertFalse(permissionReviewLinkOpenAllowed(linked, null, ready = true, expired = false))
        assertFalse(permissionReviewLinkOpenAllowed(linked, "https://example.test/other",
            ready = true, expired = false))
        assertFalse(permissionReviewLinkOpenAllowed(linked.copy(reviewUrl = "https://example.test/new"),
            url, ready = true, expired = false))
        assertFalse(permissionReviewLinkOpenAllowed(permission(), url, ready = true, expired = false))
    }

    @Test fun sessionChoiceRequiresNonBlankScopeAndLowRisk() {
        val low = permission().copy(sessionScope = listOf("修改工作目录中的文件", "访问工作目录"))
        assertEquals(listOf("修改工作目录中的文件", "访问工作目录"), permissionSessionScope(low))
        assertTrue(permissionSessionChoiceAvailable(low))
        assertFalse(permissionSessionChoiceAvailable(low.copy(sessionScope = emptyList())))
        assertFalse(permissionSessionChoiceAvailable(low.copy(sessionScope = listOf(" "))))
        assertFalse(permissionSessionChoiceAvailable(low.copy(sessionScope = listOf("ok", "bad\nline"))))
        assertFalse(permissionSessionChoiceAvailable(low.copy(sessionScope = listOf("a".repeat(513)))))
        assertFalse(permissionSessionChoiceAvailable(low.copy(highRisk = true)))
        assertFalse(permissionSessionChoiceAvailable(low.copy(risk = "may delete files")))
        assertNull(permissionSessionScope(low.copy(risk = "warning")))
        assertTrue(permissionSessionChoiceAvailable(low.copy(risk = "   ")))

        assertTrue(permissionChoiceReady(low, PermissionChoice.ONCE, ready = true, avatarReady = true))
        assertFalse(permissionChoiceReady(low, PermissionChoice.SESSION, ready = true, avatarReady = true))
        assertFalse(permissionChoiceReady(low, PermissionChoice.SESSION, ready = true, avatarReady = true,
            stage = PermissionChoice.SESSION, armed = false))
        assertTrue(permissionChoiceReady(low, PermissionChoice.SESSION, ready = true, avatarReady = true,
            stage = PermissionChoice.SESSION, armed = true))
        assertFalse(permissionChoiceReady(low.copy(sessionScope = emptyList()), PermissionChoice.SESSION,
            ready = true, avatarReady = true, stage = PermissionChoice.SESSION, armed = true))
        // Switching into the session stage resets the armed flag and never reuses the once stage.
        assertFalse(permissionChoiceReady(low, PermissionChoice.ONCE, ready = true, avatarReady = true,
            stage = PermissionChoice.SESSION, armed = true))
        assertFalse(permissionChoiceReady(low, PermissionChoice.SESSION, ready = true, avatarReady = true,
            stage = PermissionChoice.ONCE, armed = true))
        val many = (1..20).map { index -> "范围 $index：" + "完整核对细节".repeat(12) }
        assertEquals(many, permissionSessionScope(permission().copy(sessionScope = many)))
    }

    @Test fun avatarChoiceIsDisabledUntilPreviewSucceedsButDenyStaysAvailable() {
        val avatar = permission(tool = PERMISSION_TOOL_GROUP_AVATAR)
        assertTrue(permissionAvatarRequired(avatar))
        assertFalse(permissionAvatarRequired(permission(tool = "exec")))
        assertFalse(permissionAvatarRequired(permission(tool = PERMISSION_TOOL_PLUGIN_INSTALL)))
        assertFalse(permissionChoiceReady(avatar, PermissionChoice.ONCE, ready = true, avatarReady = false))
        assertFalse(permissionChoiceReady(avatar, PermissionChoice.SESSION, ready = true, avatarReady = false,
            stage = PermissionChoice.SESSION, armed = true))
        assertTrue(permissionChoiceReady(avatar, PermissionChoice.DENY, ready = true, avatarReady = false))
        assertTrue(permissionChoiceReady(avatar, PermissionChoice.ONCE, ready = true, avatarReady = true))
        assertFalse(permissionChoiceReady(avatar, PermissionChoice.ONCE, ready = false, avatarReady = true))

        val bytes = jpegBytes()
        val encoded = Base64.getEncoder().encodeToString(bytes)
        assertNotNull(validatedAvatarBytes(encoded))
        assertNull(validatedAvatarBytes("data:image/jpeg;base64,$encoded"))
        assertNull(validatedAvatarBytes(" $encoded"))
        assertNull(validatedAvatarBytes(Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))))
        assertNull(validatedAvatarBytes(Base64.getEncoder().encodeToString(
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        )))
        assertNull(validatedAvatarBytes(Base64.getEncoder().encodeToString(
            byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(MAX_AVATAR_BYTES) +
                byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        )))
    }

    @Test fun avatarBoundsAndSamplingAreBounded() {
        assertTrue(permissionAvatarBoundsAllowed(1, 1))
        assertTrue(permissionAvatarBoundsAllowed(256, 256))
        assertTrue(permissionAvatarBoundsAllowed(1024, 1024))
        assertFalse(permissionAvatarBoundsAllowed(0, 10))
        assertFalse(permissionAvatarBoundsAllowed(10, 0))
        assertFalse(permissionAvatarBoundsAllowed(1025, 1))
        assertFalse(permissionAvatarBoundsAllowed(1, 1025))
        assertFalse(permissionAvatarBoundsAllowed(2048, 1024))

        assertEquals(1, permissionAvatarSampleSize(256, 256))
        assertEquals(1, permissionAvatarSampleSize(512, 512))
        assertEquals(2, permissionAvatarSampleSize(513, 512))
        assertEquals(2, permissionAvatarSampleSize(1024, 1024))
        assertEquals(4, permissionAvatarSampleSize(2048, 2048))
        assertEquals(1, permissionAvatarSampleSize(0, 100))
        assertEquals(1, permissionAvatarSampleSize(100, 100, 0))
    }

    @Test fun riskyChoicesRequireSecondStepAndDoNotCrossChoices() {
        val risky = permission(risk = "may change external systems", highRisk = true)
        assertNull(permissionSessionScope(risky))
        assertFalse(permissionChoiceReady(risky, PermissionChoice.ONCE, ready = true, avatarReady = true))
        assertFalse(permissionChoiceReady(risky, PermissionChoice.ONCE, ready = true, avatarReady = true,
            stage = PermissionChoice.ONCE, armed = false))
        assertTrue(permissionChoiceReady(risky, PermissionChoice.ONCE, ready = true, avatarReady = true,
            stage = PermissionChoice.ONCE, armed = true))
        assertFalse(permissionChoiceReady(risky, PermissionChoice.SESSION, ready = true, avatarReady = true,
            stage = PermissionChoice.SESSION, armed = true))
        assertTrue(permissionChoiceReady(risky, PermissionChoice.DENY, ready = true, avatarReady = true))
        assertTrue(permissionChoiceReady(risky, PermissionChoice.DENY, ready = true, avatarReady = false))
    }

    @Test fun installSummaryIsOnlyUsedForPluginInstallAndBlankIsHidden() {
        val install = permission(tool = PERMISSION_TOOL_PLUGIN_INSTALL).copy(installSummary = "Demo 1.2.3 · source: sample")
        assertEquals("Demo 1.2.3 · source: sample", permissionInstallSummary(install))
        assertNull(permissionInstallSummary(install.copy(installSummary = "   ")))
        assertNull(permissionInstallSummary(install.copy(toolName = "exec")))
        val scopes = setOf(PermissionChoice.DENY, PermissionChoice.ONCE, PermissionChoice.SESSION)
        assertEquals(3, scopes.size)
    }
}
