package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.ui.formatDuration
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PresentationTest : LocalizedTest() {
    @Test fun activeDurationStartsAtObservationAndResetsOnlyForANewHostSegment() {
        val clock = SegmentClock(1_000)
        assertTrue(clock.accept(HostTurn("host", 2), 3_000))
        assertTrue(clock.accept(null, 5_000))
        assertTrue(clock.accept(HostTurn("host", 2), 8_000))
        assertEquals(1_000L, clock.since)
        assertFalse(clock.accept(HostTurn("host", 1), 10_000))
        assertTrue(clock.accept(HostTurn("host", 3), 12_000))
        assertEquals(12_000L, clock.since)
        assertTrue(clock.accept(HostTurn("replacement", 1), 15_000))
        assertFalse(clock.accept(HostTurn("host", 4), 16_000))
        assertEquals(15_000L, clock.since)
        assertEquals("6分05秒", formatDuration(365_400))
        assertEquals("0秒", formatDuration(-1))
        assertEquals("1小时0分01秒", formatDuration(3_601_000))
    }

    @Test fun hostTurnIsParsedOnStatusAndTerminalEvents() {
        for (type in listOf("status", "done", "error")) {
            val data = JSONObject("""{"sessionId":"s","event":{"type":"$type","hostTurn":{"runtime":"abc","seq":7},
                "data":{"isRunning":true}}}""")
            assertEquals(HostTurn("abc", 7), TaskPush.parse("maker:event", data).single().hostTurn)
        }
    }

    @Test fun contextUsesTheActualSessionWindowAndNeverTotalTokenUsage() {
        val row = JSONObject("""{"id":"s","totalTokenUsage":5000000,"contextWindow":200000}""")
        assertNull(row.task().contextPercent)
        assertEquals(0, row.put("contextTokens", 0).task().contextPercent)
        assertEquals(13, row.put("contextTokens", 25000).task().contextPercent)
        assertEquals(100, row.put("contextTokens", 260000).task().contextPercent)
        assertNull(row.put("contextWindow", 0).task().contextPercent)
        assertNull(row.put("contextWindow", 8000).put("contextTokens", -3).task().contextPercent)
    }

    @Test fun keepBuddyUntilAttributionReadButNeverTransferAcrossTasksOrBuddies() {
        val row = JSONObject("""{"id":"s"}""").task()
        val previous = row.copy(buddyId = "a", buddyName = "A", avatar = "🌲")
        assertEquals(previous, row.withCachedBuddy(previous))
        assertNull(row.copy(id = "other").withCachedBuddy(previous).avatar)
        assertNull(row.copy(buddyId = "b").withCachedBuddy(previous).avatar)
        assertNull(row.copy(clearedAt = 1L).withCachedBuddy(previous).avatar)
    }

    @Test fun attachmentPreviewsDoNotCrossAccountsOrDevicesAndRespectMemoryLimit() {
        val cache = PreviewImages(6)
        val key = RecentHistory.Key("a", "target", "room")
        val image = TaskAttachment("file.jpg", "image/jpeg", ByteArray(4))
        val text = TaskAttachment("f.txt", "text/plain", ByteArray(2))
        cache.put(key, "client", listOf(image, text))
        assertEquals(listOf(image), cache[key, "client"])
        assertTrue(cache[key.copy(owner = "b"), "client"].isEmpty())
        assertTrue(cache[key.copy(source = "other"), "client"].isEmpty())
        assertTrue(cache[key.copy(id = "unrelated"), "client"].isEmpty())
        cache.put(key, "later", listOf(image))
        assertTrue(cache[key, "client"].isEmpty())
        cache.clear()
        assertTrue(cache[key, "later"].isEmpty())
    }
}
