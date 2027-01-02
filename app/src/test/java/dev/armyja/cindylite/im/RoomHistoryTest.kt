package dev.armyja.cindylite.im

import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.PictureSize
import dev.armyja.cindylite.tasks.RecentHistory
import dev.armyja.cindylite.ui.TimelineHistory
import dev.armyja.cindylite.ui.mediaFrame
import dev.armyja.cindylite.ui.withGroupLines
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class RoomHistoryTest : LocalizedTest() {
    private fun id(n: Int) = UUID(0, n.toLong()).toString()
    private val key = RecentHistory.Key("account", "cloud", "group/" + id(1))
    private val media = id(4)
    private val bounds = requireNotNull(PictureSize.of(320, 80))
    private val line = ChatLine(id(2), "83", id(3), "A", "human", "text", 5L, false, listOf(media),
        roomId = id(1), quote = ChatQuote(id(7), "B", "quoted"), replyCount = 7, revision = 2L)
    private val msg = Message(line.id, "assistant", line.text, line.createdAt, imageIds = line.imageIds)
    private val member = ChatMember(id(3), "A", "human", false, "member", PRESET_DASH)
    private fun RoomHistory.store(
        id: RecentHistory.Key = key, lines: List<ChatLine> = listOf(line), messages: List<Message> = listOf(msg),
        clear: Long = 0, author: ChatMember = member
    ) = put(id, RoomRows(messages, lines.associateBy { it.id }), "42", "83", 1, clear, mapOf(author.id to author)) {
        if (it == media) bounds else null
    }

    @Test fun scopedSnapshotIncludesLearnedDimensionsAndClosesGaps() {
        val history = RoomHistory()
        history.store()
        val saved = requireNotNull(history[key])
        assertEquals(bounds, saved.bounds[media])
        assertEquals(PRESET_DASH, saved.members[id(3)]?.avatar)
        assertEquals("42", saved.cursor)
        assertEquals("83", saved.newestSequence)
        assertEquals(1, saved.sampleSize)
        assertEquals(7, saved.rows.lines[id(2)]?.replyCount)
        assertNull(history[key.copy(owner = "other")])
        assertNull(history[key.copy(id = "group/" + id(8))])
        history.clearBounds()
        assertTrue(requireNotNull(history[key]).bounds.isEmpty())
        history.remove(key)
        assertNull(history[key])
    }

    @Test fun inconsistentSnapshotsNeverReplaceCompleteOnesWithTextOnly() {
        val history = RoomHistory()
        for (lines in listOf(emptyList(), listOf(line.copy(roomId = id(9))), listOf(line.copy(threadRootId = id(8))),
            listOf(line.copy(text = "changed")), listOf(line.copy(imageIds = emptyList())))) {
            history.store()
            assertNotNull(history[key])
            history.store(lines = lines)
            assertNull(history[key])
        }
        history.store(clear = 5)
        assertNull(history[key])
        history.store(messages = listOf(msg, msg))
        assertNull(history[key])
        history.store(messages = List(351) { msg })
        assertNull(history[key])
    }

    @Test fun metadataCountsTowardBudgetAndLeastRecentlyUsedIsEvicted() {
        val history = RoomHistory(3200)
        history.store()
        assertNotNull(history[key])
        history.store(author = member.copy(avatar = "a".repeat(1400)))
        assertNull(history[key])
        history.store(lines = listOf(line.copy(authorAvatar = "a".repeat(1400))))
        assertNull(history[key])
        history.store(lines = listOf(line.copy(quote = ChatQuote(id(6), "B", "q".repeat(1400)))))
        assertNull(history[key])
        val cache = RoomHistory()
        fun scoped(n: Int) = key.copy(owner = "account$n")
        for (n in 1..12) cache.store(scoped(n))
        assertNotNull(cache[scoped(1)])
        cache.store(scoped(13))
        assertNull(cache[scoped(2)])
        assertNotNull(cache[scoped(1)])
        cache.clear()
        assertNull(cache[scoped(13)])
    }

    @Test fun onlyExplicitTombstonesMaskTheSnapshotAndUnusedIdsAreDiscarded() {
        val lines = mapOf(line.id to line)
        assertTrue(lines.removedReferences(emptySet(), setOf(id(77))).isEmpty())
        val deleted = lines.removedReferences(emptySet(), setOf(id(7), id(8)))
        assertEquals(setOf(id(7)), deleted)
        assertEquals(deleted, lines.removedReferences(deleted, emptySet()))
        assertTrue(emptyMap<String, ChatLine>().removedReferences(deleted, emptySet()).isEmpty())
    }

    @Test fun everyPartHoldsTheSameCompleteHeaderIncludingSplitMessages() {
        val text = "abc ".repeat(1500)
        val row = line.copy(text = text)
        val parts = TimelineHistory(false).project(listOf(msg.copy(text = text)), emptySet())
            .withGroupLines(mapOf(row.id to row))
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.groupLine === row })
        assertEquals("quoted", parts.single { it.first }.groupLine?.quote?.excerpt)
    }

    @Test fun mediaFramesUseServerOrCachedBoundsAndStableFallback() {
        val known = mediaFrame(bounds, 278.dp, 202.dp, false, false)
        assertEquals(69.5.dp, known.height)
        assertEquals(152.dp, mediaFrame(null, 278.dp, 202.dp, false, false).height)
        assertEquals(118.dp, mediaFrame(null, 278.dp, 118.dp, true, false).height)
        assertEquals(202.dp, mediaFrame(PictureSize.of(10, 90), 278.dp, 202.dp, false, false).height)
    }
}
