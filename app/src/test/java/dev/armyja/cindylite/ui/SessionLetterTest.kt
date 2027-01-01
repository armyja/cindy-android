package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.*
import org.junit.Assert.*
import org.junit.Test

class SessionLetterTest : LocalizedTest() {
    private val a = Computer("a", "A", "macos", true, true, false)
    private val b = Computer("b", "B", "win32", true, true, false)
    private val buddy = Buddy("writer", "小安", "", "private")
    private val task = Task("task", "日志分析", null, "", "", 0, false, "")

    @Test fun structuredCrossDeviceIdAndClientAreAuthoritativeWithoutReadingBoard() {
        val origin = SessionOrigin("b::source", "sent", "日志分析")
        val route = requireNotNull(origin.resolveSource(a.id, false, { error("roster") }, { error("board") }))
        assertFalse(route.buddy)
        assertEquals(TaskReference("source", "b", messageId = "sent"), route.reference)
        assertEquals("来自任务「日志分析」", origin.letterLabel())
        val rows = listOf(Message("sent", "user", "not this", 0), Message("row", "user", "source", 0, "sent"))
        assertSame(rows.last(), rows.linkedMessage(route.reference.messageId, search = false))
        assertNull(origin.copy(senderSessionId = "::bad").resolveSource("a", true, { emptyMap() }, { error("name") }))
        assertNull(origin.copy(senderSessionId = "local").resolveSource(null, false, { emptyMap() }, { emptyList() }))
    }

    @Test fun buddyIdsUseTheReceivingHostAndOnlyExplicitMirrorRowsCanUseUniqueNames() {
        val other = mapOf(b to listOf(buddy))
        val local = mapOf(a to listOf(buddy))
        val byId = SessionOrigin(senderBotId = "writer")
        assertNull(byId.resolveSource("a", false, { other }, { emptyList() }))
        assertTrue(byId.resolveSource("a", false, { local + other }, { emptyList() })!!.buddy)
        val byName = SessionOrigin(senderBotName = "小安")
        assertEquals("来自伙伴「小安」", byName.letterLabel())
        assertNull(byName.resolveSource("a", false, { local }, { emptyList() }))
        assertNull(byName.resolveSource("a", true, { local + other }, { emptyList() }))
        assertNull(byName.resolveSource("a", true, { other }, { emptyList() }))
        val route = byName.resolveSource("a", true, { local }, { emptyList() })
        assertEquals(TaskReference("private", "a"), route?.reference)
        assertTrue(route!!.buddy)
    }

    @Test fun unnamedMirrorKeepsItsBuddyLabelAndNeverGuessesFromTheRoster() {
        val message = requireNotNull(parseMirrorSessionMessage("〔来自伙伴〕\n正文"))
        assertEquals("来自其他伙伴", message.origin.letterLabel())
        assertEquals("正文", message.text)
        assertNull(message.origin.resolveSource(a.id, true, { error("roster") }, { error("board") }))
        val taskLetter = requireNotNull(parseMirrorSessionMessage("〔来自任务〕\n正文"))
        assertEquals("来自其他任务", taskLetter.origin.letterLabel())
    }

    @Test fun duplicateOrTruncatedTitlesNeverGuessADeviceOrTask() {
        val first = BoardSnapshot(a, listOf(task), emptyList())
        val second = BoardSnapshot(b, listOf(task), emptyList())
        val label = SessionOrigin(senderSessionTitle = task.title)
        fun lookup(vararg snapshots: BoardSnapshot) =
            label.resolveSource("a", true, { emptyMap() }, { snapshots.toList() })
        assertEquals(TaskReference("task", "a"), lookup(first)?.reference)
        assertNull(lookup(first, second))
        assertNull(lookup(second))
        assertNull(lookup(first.copy(tasks = listOf(task, task.copy(id = "other")))))
        val clipped = "x".repeat(80)
        assertNull(SessionOrigin(senderSessionTitle = clipped).resolveSource("a", true, { emptyMap() },
            { listOf(first.copy(tasks = listOf(task.copy(title = clipped)))) }))
    }

    @Test fun longLetterUsesOneCardWithSearchAndNoOwnerActionsWhileLiteralPrefixStaysMine() {
        val source = SessionOrigin("b::source", "sent", "日志分析")
        val text = "一段来自其他任务的文字。".repeat(260) + "结束"
        val letter = Message("inbox/1", "session", text, 1L, "delivery", sessionOrigin = source)
        val own = Message("mine", "user", "〔来自任务「日志分析」〕\n手动输入", 2L, "user")
        val parts = TimelineHistory(false).project(listOf(letter, own), emptySet(), columns = 34, chatColumns = 34)
        val card = parts.single { it.sessionOrigin != null }
        assertEquals("inbox/1/0", card.key)
        assertEquals("session", card.role)
        assertEquals("delivery", card.client)
        assertTrue(card.reportParts.size > 1)
        assertEquals(text, card.fullText)
        assertEquals("inbox/1", workerReportRevealId(letter, "结束"))
        assertFalse(card.hasOwnMenu(direct = true, task = false))
        assertFalse(card.hasOwnMenu(direct = false, task = true))
        assertTrue(parts.single { it.role == "user" }.hasOwnMenu(direct = true, task = false))
    }

    @Test fun imageOnlyLetterKeepsItsOriginalMediaAndStaysOutOfTextHistoryOnDisk() {
        val source = SessionOrigin(senderBotName = "小安")
        val image = Message("photo", "session", "", 1L, sessionOrigin = source,
            imageIds = listOf("media"), mediaLabels = mapOf("media" to "picture.jpg"))
        val card = TimelineHistory(false).project(listOf(image), emptySet()).single()
        assertEquals(listOf("media"), card.cloudImages)
        assertEquals("picture.jpg", card.mediaLabels["media"])
        assertEquals(source, card.sessionOrigin)
        assertNull(HistoryText.encode(listOf(image.copy(text = "hello", imageIds = emptyList())), 0))
    }
}
