package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.BuddyAction
import dev.armyja.cindylite.tasks.BuddyEntry
import dev.armyja.cindylite.tasks.BuddyField
import dev.armyja.cindylite.tasks.BuddyPage
import dev.armyja.cindylite.tasks.BuddyPageIssue
import dev.armyja.cindylite.tasks.BuddyPanel
import dev.armyja.cindylite.tasks.Message
import org.junit.Assert.*
import org.junit.Test

class BuddySettingsTest : LocalizedTest() {
    private val botId = "buddy-1"

    private fun action(
        id: String = "act-1",
        label: String = "Save",
        fields: List<BuddyField> = emptyList(),
        disabled: Boolean = false,
        destructive: Boolean = false
    ) = BuddyAction(id = id, label = label, fields = fields, disabled = disabled, destructive = destructive)

    private fun field(id: String, kind: String = "text", required: Boolean = false,
                      options: Map<String, String> = emptyMap()) =
        BuddyField(id = id, label = id, kind = kind, required = required, options = options)

    private fun panel(
        id: String = "profile",
        primitive: String = "form",
        action: BuddyAction? = null,
        values: Map<String, Any> = emptyMap(),
        entries: List<BuddyEntry> = emptyList(),
        text: String = ""
    ) = BuddyPanel(id = id, primitive = primitive, title = id, text = text, action = action,
        values = values, entries = entries)

    @Test fun resourceIdsAreScopedToThisBuddyAndDeclaredSettingsPages() {
        assertEquals(BuddyResourceKind.MAIN, buddySettingsResourceKind(botId, botId))
        assertEquals(BuddyResourceKind.AVATAR, buddySettingsResourceKind(botId, "settings:$botId/avatar"))
        assertEquals(BuddyResourceKind.MEMORY_LIST, buddySettingsResourceKind(botId, "settings:$botId/memory"))
        assertEquals(BuddyResourceKind.MEMORY_ENTRY, buddySettingsResourceKind(botId, "settings:$botId/memory/user_1"))
        assertEquals(BuddyResourceKind.SKILLS_LIST, buddySettingsResourceKind(botId, "settings:$botId/skills"))
        assertEquals(BuddyResourceKind.SKILL_NEW, buddySettingsResourceKind(botId, buddySettingsNewSkillResource(botId)))
        assertEquals(BuddyResourceKind.SKILL_DETAIL, buddySettingsResourceKind(botId, "settings:$botId/skills/reviewer"))
        assertEquals(BuddyResourceKind.CONNECTIONS_LIST, buddySettingsResourceKind(botId, "settings:$botId/connections"))
        assertEquals(BuddyResourceKind.CONNECTIONS_CATALOG, buddySettingsResourceKind(botId, "settings:$botId/connections/skill"))
        assertEquals(BuddyResourceKind.SKILL_DETAIL, buddySettingsResourceKind(botId, "settings:$botId/skills/_core"))
        assertEquals(BuddyResourceKind.CONNECTIONS_DETAIL,
            buddySettingsResourceKind(botId, "settings:$botId/connections/skill/${"a".repeat(64)}"))

        assertTrue(buddySettingsAllowedResource(botId, botId))
        assertTrue(buddySettingsAllowedResource(botId, "settings:$botId/avatar"))
        assertTrue(buddySettingsAllowedResource(botId, "settings:$botId/memory/user_1"))
        assertTrue(buddySettingsAllowedResource(botId, "settings:$botId/skills/new"))
        assertTrue(buddySettingsAllowedResource(botId, "settings:$botId/skills/_core"))
        assertTrue(buddySettingsAllowedResource(botId, "settings:$botId/connections/mcp/${"a".repeat(64)}"))
        assertFalse(buddySettingsAllowedResource(botId, "settings:$botId/connections/mcp/not-a-hash"))
        assertFalse(buddySettingsAllowedResource(botId, "settings:$botId/memory/UPPER"))
        assertFalse(buddySettingsAllowedResource(botId, "settings:other/avatar"))
        assertFalse(buddySettingsAllowedResource(botId, "${botId}xyz"))
        assertFalse(buddySettingsAllowedResource(botId, "settings:$botId/avatar/extra"))
        assertFalse(buddySettingsAllowedResource(botId, "settings:$botId/../other"))
        assertFalse(buddySettingsAllowedResource(botId, "settings:$botId/projects"))
        assertFalse(buddySettingsAllowedResource("", botId))
    }

    @Test fun featureEntriesOnlyAppearForDeclaredPanelsAndActionsStayDynamic() {
        val entries = listOf(
            BuddyEntry("skills", "个人技能", "", "settings:$botId/skills"),
            BuddyEntry("bad", "越权", "", "settings:other/skills")
        )
        val page = BuddyPage("1", "rev", "小安", listOf(
            panel("profile", action = action()),
            panel("memory", values = mapOf("memory" to false)),
            panel("skills", "list", entries = entries),
            panel("restart", "action", action = action("opaque-1", "重启伙伴")),
            panel("delete", "action", action = action("opaque-2", "删除伙伴", destructive = true))
        ))
        assertTrue(buddySettingsProfileAvailable(page, botId))
        assertTrue(buddySettingsMemoryAvailable(page, botId))
        assertFalse(buddySettingsModelsAvailable(page))
        assertFalse(buddySettingsPermissionsAvailable(page))
        assertTrue(buddySettingsSkillsAvailable(page, botId))
        assertFalse(buddySettingsSkillsAvailable(BuddyPage("2", "rev", "x", listOf(panel("skills", "list"))), botId))
        assertEquals(listOf("settings:$botId/skills"),
            buddySettingsSkillsEntries(page, botId).map { it.resourceId })
        assertEquals(listOf("opaque-1", "opaque-2"),
            buddySettingsActionPanels(page.panels).mapNotNull { it.action?.id })
        val disabledPage = BuddyPage("3", "rev", "x", listOf(
            panel("restart", "action", action = action("opaque-3", "重启伙伴", disabled = true))
        ))
        assertTrue(buddySettingsActionPanels(disabledPage.panels).single().action!!.disabled)
    }

    @Test fun formInputOnlySendsDeclaredChangedFieldsAndNeverInjectsAvatar() {
        val name = field("name", required = true)
        val description = field("description", "multiline")
        val profile = panel("profile", action = action(fields = listOf(name, description)),
            values = mapOf("name" to "小安", "description" to "旧简介"))
        val unchanged = buddySettingsBuildInput(profile, profile.action!!, emptyMap(), "小安")
        assertFalse(unchanged.valid)
        assertTrue(unchanged.input.isEmpty())

        val draft = buddySettingsUpdateDraft(profile, name, "新名字", emptyMap())
        assertTrue(buddySettingsDraftDirty(profile, draft))
        val changed = buddySettingsBuildInput(profile, profile.action!!, draft, "小安")
        assertTrue(changed.valid)
        assertEquals(mapOf("name" to "新名字"), changed.input)
        assertFalse(changed.input.containsKey("avatarImageBase64"))
        assertFalse(changed.input.containsKey("description"))
        val injected = buddySettingsBuildInput(profile, profile.action!!,
            draft + ("avatarImageBase64" to "should-not-send"), "小安")
        assertEquals(mapOf("name" to "新名字"), injected.input)

        val blank = buddySettingsUpdateDraft(profile, name, "   ", draft)
        val invalid = buddySettingsBuildInput(profile, profile.action!!, blank, "小安")
        assertFalse(invalid.valid)
        assertTrue(invalid.missingRequired)

        // Updating back to the base value removes the dirty draft entry.
        val restored = buddySettingsUpdateDraft(profile, name, "小安", draft)
        assertTrue(restored.isEmpty())
    }

    @Test fun avatarSelectToggleAndUnknownFieldsAreHandledSafely() {
        val avatarField = field("avatarImageBase64", required = true)
        val avatarPanel = panel("avatar", action = action(fields = listOf(avatarField)), values = mapOf("avatarImageBase64" to ""))
        val portraitDraft = buddySettingsUpdateDraft(avatarPanel, avatarField, "BASE64JPEG", emptyMap())
        val avatarInput = buddySettingsBuildInput(avatarPanel, avatarPanel.action!!, portraitDraft, "小安")
        assertTrue(avatarInput.valid)
        assertEquals(mapOf("avatarImageBase64" to "BASE64JPEG"), avatarInput.input)
        assertFalse(buddySettingsBuildInput(avatarPanel, avatarPanel.action!!, emptyMap(), "小安").valid)

        val select = field("permissions", "select", required = true,
            options = linkedMapOf("ask" to "询问", "auto" to "自动"))
        val toggle = field("enabled", "toggle")
        val settings = panel("permissions", action = action(fields = listOf(select, toggle)),
            values = mapOf("permissions" to "ask", "enabled" to true))
        val selectDraft = buddySettingsUpdateDraft(settings, select, "auto", emptyMap())
        val toggleDraft = buddySettingsUpdateDraft(settings, toggle, false, selectDraft)
        val selectInput = buddySettingsBuildInput(settings, settings.action!!, toggleDraft, "小安")
        assertTrue(selectInput.valid)
        assertEquals(mapOf("permissions" to "auto", "enabled" to false), selectInput.input)

        val unsupported = field("weird", "color")
        val badPanel = panel("profile", action = action(fields = listOf(unsupported)))
        val badInput = buddySettingsBuildInput(badPanel, badPanel.action!!, mapOf("weird" to "red"), "小安")
        assertTrue(badInput.unsupported)
        assertFalse(badInput.valid)
        assertTrue(badInput.input.isEmpty())
        assertTrue(buddySettingsHasUnsupportedFields(badPanel.action))
    }

    @Test fun modelSelectionValidationAndDeleteConfirmationFields() {
        val follows = field("followsDefault", "toggle")
        val chain = field("modelChain", "multiline")
        val models = panel("models", action = action(fields = listOf(follows, chain)),
            values = mapOf("followsDefault" to true, "modelChain" to "[]"))
        assertTrue(buddySettingsIncludesModelChain(models))
        assertEquals(true to "[]", buddySettingsModelSelection(models, emptyMap()))
        assertFalse(buddySettingsModelChainInvalid(models, emptyMap()))

        val customDraft = buddySettingsUpdateModelFields(models, false, "[]", emptyMap())
        assertTrue(buddySettingsDraftDirty(models, customDraft))
        assertEquals(false to "[]", buddySettingsModelSelection(models, customDraft))
        assertTrue(buddySettingsModelChainInvalid(models, customDraft))
        val modelInput = buddySettingsBuildInput(models, models.action!!, customDraft, "小安")
        assertEquals(mapOf("followsDefault" to false), modelInput.input)
        assertFalse(buddySettingsModelChainInvalid(models, buddySettingsUpdateModelFields(models, true, "[]", emptyMap())))
        val validChain = """[{"harness":"codex","model":"m","providerId":"p","effort":"","fastMode":false}]"""
        assertFalse(buddySettingsModelChainInvalid(models,
            buddySettingsUpdateModelFields(models, false, validChain, emptyMap())))
        assertTrue(buddySettingsModelChainInvalid(models,
            buddySettingsUpdateModelFields(models, false, "not-json", emptyMap())))

        val keep = field("keepLocalProject", "toggle")
        val confirmName = field("confirmName", required = true)
        val deletePanel = panel("delete", "action",
            action = action(fields = listOf(keep, confirmName), destructive = true))
        val deleteDraft = buddySettingsUpdateDraft(deletePanel, keep, true, emptyMap())
        val deleteInput = buddySettingsBuildInput(deletePanel, deletePanel.action!!, deleteDraft, "小安")
        assertTrue(deleteInput.valid)
        assertEquals(mapOf("keepLocalProject" to true, "confirmName" to "小安"), deleteInput.input)

        val oldDelete = panel("delete", "action",
            action = action(fields = listOf(confirmName), destructive = true))
        val oldInput = buddySettingsBuildInput(oldDelete, oldDelete.action!!, emptyMap(), "小安")
        assertTrue(oldInput.valid)
        assertEquals(mapOf("confirmName" to "小安"), oldInput.input)
        assertFalse(oldInput.input.containsKey("keepLocalProject"))
        val blankName = buddySettingsBuildInput(oldDelete, oldDelete.action!!, emptyMap(), " ")
        assertFalse(blankName.valid)
        assertTrue(blankName.missingRequired)
    }

    @Test fun errorCodesUseLocalizedSafeMessagesInsteadOfHostText() {
        val raw = "untrusted host text from desktop"
        val conflict = buddySettingsErrorText(BuddyPageIssue("ALREADY_EXISTS", raw))
        assertEquals(dev.armyja.cindylite.tr(R.string.buddy_settings_name_taken), conflict)
        assertFalse(conflict.contains(raw))
        val invalid = buddySettingsErrorText(BuddyPageIssue("INVALID_PARAMS", raw))
        assertEquals(dev.armyja.cindylite.tr(R.string.buddy_settings_invalid), invalid)
        assertFalse(invalid.contains(raw))
        assertEquals(dev.armyja.cindylite.tr(R.string.buddy_settings_changed),
            buddySettingsErrorText(BuddyPageIssue("PRECONDITION_FAILED", "")))
        assertEquals(dev.armyja.cindylite.tr(R.string.buddy_settings_offline),
            buddySettingsErrorText(BuddyPageIssue("OFFLINE", "")))
        assertEquals(dev.armyja.cindylite.tr(R.string.buddy_settings_unconfirmed),
            buddySettingsErrorText(BuddyPageIssue("UNCONFIRMED", "")))
        assertEquals(dev.armyja.cindylite.tr(R.string.buddy_settings_unsupported),
            buddySettingsErrorText(BuddyPageIssue("UNSUPPORTED", "")))
        assertEquals(dev.armyja.cindylite.tr(R.string.buddy_settings_failed),
            buddySettingsErrorText(IllegalStateException(raw)))
    }

    @Test fun messageSearchStaysWithinLoadedConversationAndKeepsNewestFirst() {
        val rows = listOf(
            Message("1", "user", "Hello there", 100L, author = "我"),
            Message("2", "assistant", "HELLO again", 200L, author = "小安"),
            Message("3", "assistant", "no match", 300L),
            Message("4", "assistant", "   ", 400L)
        )
        val matches = buddySettingsSearchMessages(rows, " hello ")
        assertEquals(listOf("2", "1"), matches.map { it.id })
        assertTrue(buddySettingsSearchMessages(rows, "   ").isEmpty())
        assertTrue(buddySettingsSearchMessages(rows, "missing").isEmpty())
        val many = (1..90).map { Message("m$it", "assistant", "needle $it", it.toLong()) }
        assertEquals(80, buddySettingsSearchMessages(many, "needle").size)
        assertEquals(90, buddySettingsSearchMessages(many, "needle").first().createdAt.toInt())
        val preview = buddySettingsMessagePreview("line one\n\nline two " + "x".repeat(400), 40)
        assertTrue(preview.length <= 40)
        assertFalse(preview.contains("\n"))
        assertTrue(preview.endsWith("…"))
    }

    @Test fun hostLabelShowsNameAndPresenceWithoutLeakingRawDeviceId() {
        val id = "device-secret-123"
        val online = Computer(id, "工作电脑", "darwin", true, true, false)
        val offline = online.copy(online = false)
        val onlineLabel = buddySettingsHostLabel(listOf(online), id)
        assertTrue(onlineLabel.contains("工作电脑"))
        assertTrue(onlineLabel.contains(dev.armyja.cindylite.tr(R.string.buddy_settings_presence_online)))
        assertFalse(onlineLabel.contains(id))
        val offlineLabel = buddySettingsHostLabel(listOf(offline), id)
        assertTrue(offlineLabel.contains("工作电脑"))
        assertTrue(offlineLabel.contains(dev.armyja.cindylite.tr(R.string.buddy_settings_presence_offline)))
        val unknown = buddySettingsHostLabel(emptyList(), id)
        assertEquals(dev.armyja.cindylite.tr(R.string.buddy_settings_host_unknown), unknown)
        assertFalse(unknown.contains(id))
    }
}
