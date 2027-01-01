package dev.armyja.cindylite.notify

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class NoticePolicyTest {
    private val syntheticId = "00000000-0000-4000-8000-000000000000"

    @Test fun keysMustBeSafeKindOrEventIdentifiersOnly() {
        assertTrue(noticeKeyAllowed("chat/$syntheticId"))
        assertTrue(noticeKeyAllowed("done/0000"))
        assertTrue(noticeKeyAllowed("reply_1:event-2"))
        assertFalse(noticeKeyAllowed(""))
        assertFalse(noticeKeyAllowed("a".repeat(161)))
        assertFalse(noticeKeyAllowed("chat/hello world"))
        assertFalse(noticeKeyAllowed("chat/你好"))
        assertFalse(noticeKeyAllowed("chat/$syntheticId\nsecond line"))
        assertFalse(noticeKeyAllowed("chat/\u0000"))
    }

    @Test fun previewOffHidesEveryNoticeTitleAndTextAndPreviewOnSanitizes() {
        val notice = DeliveryNotice(
            key = "chat/$syntheticId",
            kind = NoticeKind.CHAT,
            title = "  Alice\nsecret\u202E  ",
            text = "  first line\nsecond   line  "
        )
        val hidden = noticeDisplay(notice, preview = false, fallbackTitle = "New message")
        assertEquals("New message", hidden.title)
        assertNull(hidden.text)
        assertFalse(hidden.title.contains("Alice"))
        assertFalse(hidden.title.contains("secret"))

        val shown = noticeDisplay(notice, preview = true, fallbackTitle = "New message")
        assertEquals("Alice secret", shown.title)
        assertEquals("first line second line", shown.text)

        val empty = noticeDisplay(notice.copy(title = "  ", text = "\u202A "), preview = true,
            fallbackTitle = "Fallback")
        assertEquals("Fallback", empty.title)
        assertNull(empty.text)
    }

    @Test fun previewTextIsBoundedWithoutSplittingSurrogates() {
        val long = "a".repeat(300)
        val limited = noticeDisplay(DeliveryNotice("event/1", NoticeKind.DONE, long, long),
            preview = true, fallbackTitle = "Done")
        assertTrue(limited.title.endsWith("…"))
        assertTrue(limited.title.length <= 120)
        assertNotNull(limited.text)
        assertTrue(limited.text!!.length <= 240)
        val emoji = "😀".repeat(60)
        val shortened = safeNoticeText(emoji, 5)
        assertNotNull(shortened)
        assertFalse(shortened!!.endsWith(Character.toString('\uD83D')))
    }

    @Test fun eachKindUsesADistinctFixedLowNoiseSlot() {
        val kinds = NoticeKind.entries
        assertEquals(4, kinds.toSet().size)
        assertEquals(kinds.size, kinds.map(::noticeNotificationId).toSet().size)
        assertEquals(kinds.size, kinds.map(::noticeNotificationTag).toSet().size)
        assertEquals("notice_chat", noticeNotificationTag(NoticeKind.CHAT))
        assertTrue(kinds.all { noticeNotificationTag(it).startsWith("notice_") })
        assertTrue(kinds.all { !noticeNotificationTag(it).contains(" ") && !noticeNotificationTag(it).contains("/") })
    }

    @Test fun dedupeCacheIsBoundedAndThreadSafeForConcurrentEmitters() {
        val cache = NoticeKeyCache(limit = 3)
        assertTrue(cache.accept("a"))
        assertFalse(cache.accept("a"))
        assertTrue(cache.accept("b"))
        assertTrue(cache.accept("c"))
        assertEquals(3, cache.size())
        assertTrue(cache.accept("d"))
        assertEquals(3, cache.size())
        assertTrue(cache.accept("a"))
        cache.clear()
        assertEquals(0, cache.size())

        val concurrent = NoticeKeyCache(limit = 8)
        val unique = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        repeat(8) {
            pool.execute {
                start.await()
                if (concurrent.accept("same/$syntheticId")) unique.incrementAndGet()
            }
        }
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(1, unique.get())
    }

    @Test fun alertThrottleKeepsBurstsQuietButAllowsLaterAlerts() {
        assertTrue(noticeShouldAlert(lastAlertAt = null, now = 10_000L))
        assertFalse(noticeShouldAlert(lastAlertAt = 10_000L, now = 10_500L))
        assertFalse(noticeShouldAlert(lastAlertAt = 10_000L, now = 11_499L))
        assertTrue(noticeShouldAlert(lastAlertAt = 10_000L, now = 11_500L))
        assertTrue(noticeShouldAlert(lastAlertAt = 10_000L, now = 9_000L))
    }
}
