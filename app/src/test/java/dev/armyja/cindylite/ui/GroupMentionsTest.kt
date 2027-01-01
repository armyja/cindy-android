package dev.armyja.cindylite.ui

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.armyja.cindylite.im.ChatMember
import dev.armyja.cindylite.tasks.BuddyReference
import org.junit.Assert.*
import org.junit.Test

class GroupMentionsTest {
    private val ada = ChatMember("a", "Ada", "bot", false, "member")
    private val lin = ChatMember("b", "小林", "human", false, "member")
    private val other = ada.copy(id = "other")

    private fun field(text: String, cursor: Int = text.length) = TextFieldValue(text, TextRange(cursor))

    @Test fun sharedEditorKeepsExplicitIdsUntilTheLabelChanges() {
        val editor = GroupEditor("", emptyList())
        var saved = emptyList<BuddyReference>()
        val input = BuddyInput("task", saved, { error("no network") }) { _, tags -> saved = tags }
        fun type(text: String) = editor.edit(field(text), input) { error("unexpected untagged input") }
        type("mail@example.org")
        assertNull(editor.query(listOf(ada)))
        type("粘贴文本@")
        assertNull(editor.query(listOf(ada)))
        type("")
        type("＠")
        assertTrue(editor.insert(other, listOf(ada, other)))
        editor.publishBuddy(input)
        assertEquals(listOf(BuddyReference(0, 4, "other", "Ada")), saved)
        type("👋 @Ada ")
        assertEquals(3, saved.single().start)
        type("👋 @Ava ")
        assertTrue(saved.isEmpty())
        type("👋 @Ada ")
        assertTrue(saved.isEmpty())
    }

    @Test fun queryUsesTheCaretAndAllowsChineseAndFullWidthAtSigns() {
        assertEquals(GroupMentionQuery(0, 1, ""), groupMentionQuery(field("@")))
        assertEquals(GroupMentionQuery(1, 3, "小"), groupMentionQuery(field("请＠小跟进", 3)))
        assertEquals(GroupMentionQuery(3, 6, "Ad"), groupMentionQuery(field("👋请@Ad，@小林", 6)))
        assertEquals(GroupMentionQuery(4, 5, ""), groupMentionQuery(field("请@小林＠")))
        assertNull(groupMentionQuery(field("还没有输入名字", 0)))
        assertNull(groupMentionQuery(TextFieldValue("@Ad", TextRange(1, 3))))
    }

    @Test fun emailAndCompletedQueriesDoNotReopenThePicker() {
        for (text in listOf("name@example.org", "name+tag@exam", "a.@", "_@", "2＠", "x-@", "%@", "a@b@c",
            "@Ada ", "@Ada\n", "@Ada 继续", "@" + "a".repeat(33))) {
            assertNull(text, groupMentionQuery(field(text)))
        }
        val pick = GroupMention(ada, 0, 4)
        assertNull(groupMentionQuery(field("@Ada ", 4), listOf(pick)))
        assertNull(groupMentionQuery(field("@Ada ", 2), listOf(pick)))
    }

    @Test fun namesWithSpacesAndLongNamesNeedARealPrefix() {
        val mary = ada.copy(name = "Mary Jane")
        val long = lin.copy(name = "名".repeat(36))
        val roster = listOf(mary, long)
        assertEquals("ＭＡＲＹ j", groupMentionQuery(field("＠ＭＡＲＹ j"), candidates = roster)?.query)
        assertNull(groupMentionQuery(field("@Mary "), candidates = roster))
        assertNull(groupMentionQuery(field("@Mary X"), candidates = roster))
        assertNotNull(groupMentionQuery(field("@" + "名".repeat(33)), candidates = roster))
        val edit = insertGroupMention(field("找@mary j"), emptyList(), mary)
        assertEquals("找@Mary Jane ", edit.value.text)
        assertEquals(GroupMention(mary, 1, 11), edit.mentions.single())
    }

    @Test fun prefixMatchesComeFirstAndEachGroupKeepsItsOrder() {
        val first = lin.copy(name = "Hello Ada")
        val second = other.copy(name = "ADA helper")
        val self = ada.copy(id = "self", mine = true)
        val members = listOf(first, self, second, lin, ada)
        assertEquals(listOf(second, ada, first), filterGroupMentionCandidates("Ａd", members))
        assertEquals(listOf(first, second, lin, ada), filterGroupMentionCandidates("", members))
        val original = field("请@")
        assertEquals(GroupMentionEdit(original, emptyList()), insertGroupMention(original, emptyList(), self))
    }

    @Test fun insertReplacesOnlyTheQueryAndReusesTheSpaceUnderTheCaret() {
        val edit = insertGroupMention(field("👋请＠小 看一下", 5), emptyList(), lin)
        assertEquals("👋请@小林 看一下", edit.value.text)
        assertEquals(TextRange(7), edit.value.selection)
        assertEquals(GroupMention(lin, 3, 6), edit.mentions.single())
        assertNull(edit.value.composition)
        val middle = insertGroupMention(field("请@A确认", 3), emptyList(), ada)
        assertEquals("请@Ada 确认", middle.value.text)
        assertEquals(TextRange(6), middle.value.selection)
    }

    @Test fun buttonRespectsSelectionAndShiftsOnlyTheFollowingRanges() {
        val original = TextFieldValue("@Ada 发给谁 @小林", TextRange(8, 5))
        val picks = restoreGroupMentions(original.text, listOf(ada, lin))
        val edit = insertGroupMention(original, picks, other)
        assertEquals("@Ada @Ada @小林", edit.value.text)
        assertEquals(TextRange(10), edit.value.selection)
        assertEquals(listOf(GroupMention(ada, 0, 4), GroupMention(other, 5, 9),
            GroupMention(lin, 10, 13)), edit.mentions)
        assertEquals("Hi @Ada there", insertGroupMention(field("Hithere", 2), emptyList(), ada).value.text)
    }

    @Test fun overlappingAnExistingMentionReplacesItsIdEvenWhenTheLabelIsUnchanged() {
        val before = TextFieldValue("@Ada 下一位", TextRange(0, 4))
        val edit = insertGroupMention(before, listOf(GroupMention(ada, 0, 4)), other)
        assertEquals(before.text, edit.value.text)
        assertEquals(GroupMention(other, 0, 4), edit.mentions.single())
    }

    @Test fun editsKeepUnaffectedMentionsAndInvalidateRenamesOrDeletedLabels() {
        val text = "@Ada 和 @小林"
        val picks = restoreGroupMentions(text, listOf(ada, lin))
        assertEquals(listOf(GroupMention(ada, 2, 6), GroupMention(lin, 9, 12)),
            updateGroupMentions(field(text, 0), field("👋$text", 2), picks))
        assertEquals(listOf(GroupMention(lin, 7, 10)),
            updateGroupMentions(field(text), field("@Ava 和 @小林"), picks))
        assertEquals(listOf(GroupMention(ada, 0, 4)),
            updateGroupMentions(field(text), field("@Ada 和 @小王"), picks))
        assertEquals(listOf(GroupMention(lin, 2, 5)),
            updateGroupMentions(TextFieldValue(text, TextRange(0, 5)), field("和 @小林", 0), picks))
        assertSame(picks, updateGroupMentions(field(text), field(text, 0), picks))
    }

    @Test fun wordBoundaryChangesCannotQuietlyKeepAnOldRecipient() {
        val picks = listOf(GroupMention(ada, 0, 4))
        assertTrue(updateGroupMentions(field("@Ada"), field("@Adam"), picks).isEmpty())
        assertTrue(updateGroupMentions(field("@Ada", 0), field("foo@Ada", 3), picks).isEmpty())
        assertEquals(picks, updateGroupMentions(field("@Ada"), field("@Ada，收到"), picks))
        assertTrue(updateGroupMentions(field("@Ada"), field(""), picks).isEmpty())
    }

    @Test fun deletionUsesTheRealSelectionWhenNamesRepeat() {
        val text = "@Ada @Ada "
        val picks = listOf(GroupMention(ada, 0, 4), GroupMention(other, 5, 9))
        assertEquals(picks, restoreGroupMentions(text, listOf(ada, other)))
        assertEquals(listOf(GroupMention(other, 0, 4)),
            updateGroupMentions(TextFieldValue(text, TextRange(5, 0)), field("@Ada ", 0), picks))
        assertEquals(listOf(GroupMention(ada, 0, 4)),
            updateGroupMentions(TextFieldValue(text, TextRange(5, 10)), field("@Ada "), picks))
        assertTrue(restoreGroupMentions("@Ada ", listOf(ada, other)).isEmpty())
    }

    @Test fun restoredDraftOnlyUsesExplicitRecipientsAndPrefersLongerNames() {
        val helper = other.copy(name = "Ada Help")
        val text = "mail@Ada @Adam @Ada Help 与@Ada，@小林"
        val picks = restoreGroupMentions(text, listOf(ada, helper))
        assertEquals(listOf(helper, ada), picks.map { it.member })
        assertEquals(listOf("@Ada Help", "@Ada"), picks.map { text.substring(it.start, it.end) })
        assertTrue(restoreGroupMentions(text, emptyList()).isEmpty())
        assertTrue(restoreGroupMentions("@Ada", listOf(ada.copy(name = "Ava"))).isEmpty())
    }
}
