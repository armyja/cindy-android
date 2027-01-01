package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class BuddyUnreadTest : LocalizedTest() {
    private val host = BuddyUnread(lastReplyAt = 200, lastReadAt = 100, unreadCount = 2, topicUnreadCount = 1)
    private val buddy = Buddy("bot_A-1", "Writer", "", "room", unread = host)

    @Test fun rosterReadsOnlyTheDisplayFieldsAndDoesNotAcknowledge() = runTest {
        val list = WorkspaceApi { channel, _ ->
            assertEquals("maker:remote-resources:list", channel)
            JSONObject("""{"collectionId":"teammates","items":[{
                "ref":{"collectionId":"teammates","kind":"bot","id":"bot_A-1"},
                "display":{"title":"Writer","lastReplyAt":200,"lastReadAt":100,"unreadCount":2,"topicUnreadCount":1},
                "links":[{"rel":"conversation","target":{"kind":"session","sessionId":"room"}}]
            }]}""")
        }.buddies()
        assertEquals(buddy, list.single())
        assertEquals(2, list.single().unread.mainCount)
        assertEquals(3, list.single().unread.count)
    }

    @Test fun initialRosterAvoidsInventingHistoryAndHonorsAnExplicitCountWithoutAHostCursor() {
        assertEquals(0, BuddyUnread(200).count)
        assertEquals(0, BuddyUnread(200, 100).count)
        assertEquals(0, BuddyUnread(200, 0, 0).count)
        assertEquals(2, BuddyUnread(200, null, 2).count)
        assertEquals(2, BuddyUnread(200, 0, 2).count)
        assertEquals(2, BuddyUnread(unreadCount = 2).count)
        assertEquals(0, BuddyUnread(200, 200, 2).count)
        assertEquals(2, BuddyUnread(200, 200, 2, 2).count)
        val legacy = BuddyUnread(300).merge(BuddyUnread(200))
        assertEquals(1, legacy.count)
        assertEquals(0, legacy.readThrough(300).count)
        assertEquals(1, BuddyUnread(300, 0, 0).merge(BuddyUnread(200, 0, 0)).count)
    }

    @Test fun staleRosterCannotReopenAReadReplyAndNewerReplyOrTopicRemainsUnread() {
        assertEquals(3, host.readThrough(199).count)
        val read = host.readThrough(200)
        assertEquals(0, read.mainCount)
        assertEquals(1, read.count)
        assertEquals(1, host.merge(read).count)
        assertEquals(1, host.merge(read).readThrough(10).count)
        assertEquals(1, BuddyUnread(201, 100, 1).merge(read).count)
        val seenOnAnotherDevice = BuddyUnread(201, 201, 0).merge(read)
        assertEquals(0, seenOnAnotherDevice.count)
        assertEquals(0, BuddyUnread(201, 100, 4).merge(seenOnAnotherDevice).count)
    }

    @Test fun onlyRenderedPartnerRepliesAdvanceTheReadPosition() {
        val reply = Message("answer", "assistant", "hello", 185)
        val messages = listOf(reply.copy(role = "user", createdAt = 290),
            reply.copy(role = "system", createdAt = 280), reply.copy(role = "error", createdAt = 270),
            reply.copy(id = "pending/1", createdAt = 260), reply.copy(text = "", createdAt = 250))
        assertNull(buddy.lastVisibleReplyAt(messages))
        assertEquals(185L, buddy.lastVisibleReplyAt(messages + reply + reply.copy(createdAt = 170)))
        assertEquals(190L, buddy.lastVisibleReplyAt(messages + reply.copy(createdAt = 190, text = "", taskImages = listOf("photo"))))
        assertNull(buddy.copy(sessionId = null).lastVisibleReplyAt(listOf(reply)))
    }

    @Test fun readIsBoundToOneBotAndOneMainSessionAndReturnsTheActualAcknowledgement() = runTest {
        var calls = 0
        val rpc = TaskRpc { channel, args ->
            calls++
            assertEquals("maker:remote-resources:invoke", channel)
            assertEquals(1, args.length())
            val action = args.getJSONObject(0)
            assertEquals(1, action.getJSONObject("client").getInt("protocolVersion"))
            assertEquals("teammates", action.getString("collectionId"))
            assertEquals("read", action.getString("actionId"))
            val ref = action.getJSONObject("resourceRef")
            assertEquals("teammates", ref.getString("collectionId"))
            assertEquals("bot", ref.getString("kind"))
            assertEquals(buddy.id, ref.getString("id"))
            assertEquals(1, action.getJSONObject("input").length())
            assertEquals(180, action.getJSONObject("input").getInt("at"))
            JSONObject("""{"effects":[],"lastReadAt":170}""")
        }
        assertNull(rpc.markBuddyRead(buddy, "else", 180))
        assertNull(rpc.markBuddyRead(buddy, "room", 0))
        assertNull(rpc.markBuddyRead(buddy.copy(id = "../wrong"), "room", 180))
        assertNull(rpc.markBuddyRead(buddy.copy(unread = BuddyUnread()), "room", 180))
        assertEquals(100L, rpc.markBuddyRead(buddy, "room", 90))
        assertEquals(170L, rpc.markBuddyRead(buddy.copy(unread = host.readThrough(180)), "room", 180))
        assertEquals(1, calls)
    }

    @Test fun malformedCountsTimesAndReceiptsNeverAdvanceTheCursor() = runTest {
        val invalid = JSONObject("""{"lastReplyAt":"1","lastReadAt":-2,"unreadCount":3.5,"topicUnreadCount":-1}""")
        assertEquals(BuddyUnread(), invalid.buddyUnread())
        assertEquals(Int.MAX_VALUE, BuddyUnread(10, 1, Int.MAX_VALUE, 1).count)
        for (response in listOf(null, JSONObject(), JSONObject().put("lastReadAt", -1))) {
            val rpc = TaskRpc { _, _ -> response }
            assertTrue(runCatching { rpc.markBuddyRead(buddy, "room", 180) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun visibleTailRecordsLocalReadEvenWhenHostFenceDiffersAndNeverFakesHostAck() {
        val local = host.localReadThrough(185)
        assertEquals(100L, local.lastReadAt)
        assertEquals(200L, local.localReadAt)
        assertEquals(200L, local.readAt)
        assertEquals(0, local.mainCount)
        assertEquals(1, local.count)

        val stale = BuddyUnread(lastReplyAt = 200, lastReadAt = 100, unreadCount = 2, topicUnreadCount = 1)
            .merge(local)
        assertEquals(0, stale.mainCount)
        assertEquals(1, stale.count)
        assertEquals(200L, stale.localReadAt)
        assertEquals(100L, stale.lastReadAt)

        val acknowledged = local.hostAcknowledged(170)
        assertEquals(170L, acknowledged.lastReadAt)
        assertEquals(200L, acknowledged.localReadAt)
        assertEquals(0, acknowledged.mainCount)
        assertEquals(1, acknowledged.count)
        assertEquals(100L, local.hostAcknowledged(100).lastReadAt)
        assertEquals(100L, local.hostAcknowledged(0).lastReadAt)
        assertEquals(100L, local.hostAcknowledged(-5).lastReadAt)
        assertNull(BuddyUnread(200, null, 2).hostAcknowledged(170).lastReadAt)

        val hostOnly = host.hostAcknowledged(170)
        assertEquals(0L, hostOnly.localReadAt)
        val mergedHost = BuddyUnread(lastReplyAt = 200, lastReadAt = 100, unreadCount = 2, topicUnreadCount = 1)
            .merge(hostOnly)
        assertEquals(170L, mergedHost.lastReadAt)
        assertEquals(0L, mergedHost.localReadAt)
        assertEquals(2, mergedHost.mainCount)
    }

    @Test fun localReadWithoutHostCursorNeverClaimsAcknowledgementAndStillReadsTail() {
        val legacy = BuddyUnread(lastReplyAt = 200, unreadCount = 2).localReadThrough(200)
        assertNull(legacy.lastReadAt)
        assertEquals(200L, legacy.localReadAt)
        assertEquals(0, legacy.mainCount)
        assertEquals(0, legacy.count)
    }

    @Test fun newerReplyAfterLocalReadAndIndependentTopicsRemainUnread() {
        val read = host.localReadThrough(200)
        val newer = BuddyUnread(lastReplyAt = 300, lastReadAt = 100, unreadCount = 2, topicUnreadCount = 1).merge(read)
        assertEquals(2, newer.mainCount)
        assertEquals(1, newer.topicUnreadCount)
        assertEquals(3, newer.count)
        assertEquals(200L, newer.localReadAt)

        val topicOnly = BuddyUnread(lastReplyAt = 200, lastReadAt = 100, unreadCount = 0, topicUnreadCount = 3).merge(read)
        assertEquals(0, topicOnly.mainCount)
        assertEquals(3, topicOnly.count)

        val ackDoesNotLowerLocal = BuddyUnread(lastReplyAt = 300, lastReadAt = 100, unreadCount = 2, topicUnreadCount = 1)
            .merge(read.hostAcknowledged(250))
        assertEquals(250L, ackDoesNotLowerLocal.lastReadAt)
        assertEquals(200L, ackDoesNotLowerLocal.localReadAt)
        assertEquals(2, ackDoesNotLowerLocal.mainCount)
    }

    @Test fun localAndHostReadsStayBoundToTheMatchingBotAndSession() {
        val original = host
        val row = Buddy("bot_A-1", "Writer", "", "room", unread = original)
        val otherSession = row.copy(sessionId = "other")
        val otherBot = row.copy(id = "bot_B-2")
        val rows = listOf(row, otherSession, otherBot)

        val local = rows.localReadThrough(row, 185)
        assertEquals(200L, local[0].unread.localReadAt)
        assertEquals(0, local[0].unread.mainCount)
        assertEquals(original, local[1].unread)
        assertEquals(original, local[2].unread)

        val hostOnly = rows.hostReadAcknowledged(row.id, "room", 170)
        assertEquals(170L, hostOnly[0].unread.readAt)
        assertEquals(0L, hostOnly[0].unread.localReadAt)
        val acknowledged = local.hostReadAcknowledged(row.id, "room", 170)
        assertEquals(170L, acknowledged[0].unread.lastReadAt)
        assertEquals(200L, acknowledged[0].unread.readAt)
        assertEquals(100L, acknowledged[1].unread.lastReadAt)
        assertEquals(100L, acknowledged[2].unread.lastReadAt)

        val merged = listOf(row.copy(unread = BuddyUnread(200, 100, 2, 1)),
            otherSession.copy(unread = BuddyUnread(200, 100, 2, 1)))
            .withReadPositions(listOf(local[0]))
        assertEquals(0, merged[0].unread.mainCount)
        assertEquals(2, merged[1].unread.mainCount)
        assertEquals(original, row.copy(sessionId = null).localReadThrough(185).unread)
    }

    @Test fun rosterAdvancingDuringVisibilityDwellKeepsTheUnseenReplyUnread() {
        val opened = Buddy("bot_A-1", "Writer", "", "room", unread = host)
        val newer = opened.copy(unread = BuddyUnread(300L, 100L, 3, 1))
        val current = listOf(newer).localReadThrough(opened, 185L).single().unread
        assertEquals(200L, current.localReadAt)
        assertTrue(current.mainCount > 0)
        assertEquals(1, current.topicUnreadCount)
        assertEquals(100L, current.lastReadAt)
        assertEquals(newer, listOf(newer).localReadThrough(opened, 0).single())
    }
}
