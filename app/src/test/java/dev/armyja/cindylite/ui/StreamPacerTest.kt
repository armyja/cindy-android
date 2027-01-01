package dev.armyja.cindylite.ui

import org.junit.Assert.*
import org.junit.Test

class StreamPacerTest {
    private fun reveals(s: String, atomic: List<IntRange> = emptyList()): List<String> {
        val p = StreamPacer()
        p.offer(s, 0, atomic)
        return (0L..StreamPacer.MAX_DELAY_MS).map { s.take(p.advance(it)) }.distinct()
    }

    @Test fun firstUnitIsImmediateAndBurstsKeepMovingWithoutATypewriterRate() {
        val p = StreamPacer()
        val input = "我认为可以这样优化"
        p.offer(input, 0)
        assertEquals(1, p.shown)
        assertTrue(p.advance(54) in 2 until input.length)
        val larger = input + "看看批量追加的文字".repeat(12)
        p.offer(larger, 55)
        assertTrue(p.advance(88) > input.length)
        assertEquals(larger.length, p.advance(55 + StreamPacer.MAX_DELAY_MS))
        assertFalse(p.pending)
        assertEquals(larger.length, p.advance(20_000))
    }

    @Test fun avoidPartialWordsEmojiAndCombiningMarks() {
        assertEquals(listOf("Hello ", "Hello world", "Hello world你", "Hello world你好"),
            reveals("Hello world你好"))
        assertEquals(listOf("👍🏽", "👍🏽🇨🇦", "👍🏽🇨🇦👩‍💻", "👍🏽🇨🇦👩‍💻e\u0301"),
            reveals("👍🏽🇨🇦👩‍💻e\u0301"))
        val p = StreamPacer()
        p.offer("\uD83D", 0)
        assertEquals(0, p.shown)
        p.offer("😀", 12)
        assertEquals(2, p.advance(200))
    }

    @Test fun inlineCodeAndLinkLabelsAppearAsCompleteUnits() {
        val s = "看git diff和详情页"
        assertEquals(listOf("看", "看git diff", "看git diff和", s),
            reveals(s, listOf(1..8, 10..12)))
    }

    @Test fun evenContinuousPacketsCannotPostponeOlderContentAt60Or120Hz() {
        for (frameMs in listOf(8L, 17L)) {
            val p = StreamPacer()
            var text = ""
            val pending = mutableListOf<Pair<Long, Int>>()
            repeat(90) { i ->
                val now = i * frameMs
                text += "字".repeat(1 + i % 5)
                p.offer(text, now)
                pending.add(now to text.length)
                val visible = p.advance(now)
                assertTrue(pending.all { now < it.first + StreamPacer.MAX_DELAY_MS || visible >= it.second })
                assertTrue(visible in 1..text.length)
            }
            assertEquals(text.length, p.advance(10_000))
            assertFalse(p.pending)
        }
    }

    @Test fun finishingOrReplacingTheMarkdownTailNeverReplaysEarlierText() {
        val p = StreamPacer()
        p.offer("输出**内容", 0)
        p.offer("输出内容", 18)
        assertEquals(4, p.shown)
        assertFalse(p.pending)
        p.offer("输出内容，接着追加", 30)
        assertTrue(p.pending)
        p.finish("立即完成")
        assertEquals(4, p.shown)
        assertFalse(p.pending)
        p.offer("", 60)
        p.offer("新的回答", 61)
        assertEquals(1, p.shown)
    }

    @Test fun fadesAreSubtleMonotonicAndStopAtFullOpacity() {
        val values = (0L..StreamPacer.FADE_MS).map(StreamPacer::opacity)
        assertTrue(values.first() in .3f.. .6f)
        assertTrue(values.zipWithNext().all { (a, b) -> a <= b })
        assertEquals(1f, StreamPacer.opacity(140), 0f)
        assertEquals(1f, StreamPacer.opacity(50_000), 0f)
    }
}
