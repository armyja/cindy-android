package dev.armyja.cindylite.tasks

import org.junit.Assert.*
import org.junit.Test

class CardSegmentsTest {
    private val open = "```cindy-ui"
    private val close = "```"
    private val first = """{"version":1,"seq":1,"op":"create","id":"msg","kind":"text","props":{"text":"开始"}}"""
    private val append = """{"seq":2,"op":"append","id":"msg","text":" → 完成 🎉"}"""

    private fun fenced(body: String) = "$open\n$body\n$close"

    private fun CardSegment.parse(live: Boolean = false) = parseAnswerCard(text, this.open && live)
    private fun AnswerCard.body() = roots.single().props.getString("text")

    @Test fun plainTextInlineReferencesAndQuotedCodeStayOnNormalMarkdownPath() {
        for (source in listOf(
            "", "普通正文\n\n**加粗**、列表和链接", "写法是 $open，然后换行。",
            "> $open\n> $first\n> $close", "\\$open\n$first\n$close",
            "```cindy-ui-extra\n$first\n$close", "$open json\n$first\n$close",
            "```cindy-u", "~~~cindy-ui\n$first\n~~~"
        )) assertTrue(source, cardSegments(source).isEmpty())
    }

    @Test fun codeExamplesNeverBecomeCardsAndOnlyTheirMatchingFenceResumesParsing() {
        for (outer in listOf("````", "~~~~")) {
            val example = outer + "markdown\n" + fenced(first) + "\n" +
                outer.take(3) + "\n" + fenced(append) + "\n"
            assertTrue(cardSegments(example).isEmpty())
            val prefix = example + outer + "\n\n示例结束\n"
            val parts = cardSegments(prefix + fenced(first))
            assertEquals(listOf(false, true), parts.map { it.card })
            assertEquals(prefix, parts.first().text)
            assertEquals("开始", requireNotNull(parts.last().parse()).body())
        }
    }

    @Test fun preservesCrLfUnicodeAndWhitespaceAroundStandaloneFences() {
        val before = "前言 🧩  \r\n\r\n"
        val after = "  \r\n结尾  "
        val parts = cardSegments(before + "  $open \r\n$first\r\n  $close\t\r\n" + after)
        assertEquals(listOf(false, true, false), parts.map { it.card })
        assertEquals(listOf(before, first + "\r\n", after), parts.map { it.text })
        assertFalse(parts.any { it.open })
        assertEquals("开始", requireNotNull(parts[1].parse()).body())
    }

    @Test fun mixedAndAdjacentCardsKeepIndependentOperationSequencesAndTextBoundaries() {
        val second = first.replace("开始", "内容含有 ``` 和 ```cindy-ui")
        val source = "之前\n" + fenced("$first\n$append") + "\n中间\n" +
            fenced("not JSON") + "\n" + fenced(second) + "\n之后"
        val parts = cardSegments(source)
        assertEquals(listOf(false, true, false, true, true, false), parts.map { it.card })
        assertEquals(listOf("之前\n", "中间\n", "之后"), parts.filterNot { it.card }.map { it.text })
        assertEquals("开始 → 完成 🎉", requireNotNull(parts[1].parse()).body())
        assertNull(parts[3].parse())
        assertEquals("内容含有 ``` 和 ```cindy-ui", requireNotNull(parts[4].parse()).body())
        assertFalse(parts.any { it.open })
    }

    @Test fun openFenceAndFirstUnterminatedOperationDoNotEmitAnInteractiveTree() {
        for (source in listOf(open, "$open\n", "$open\n$first")) {
            val part = cardSegments(source).single()
            assertTrue(part.card)
            assertTrue(part.open)
            assertNull(part.parse(live = true))
        }
        val emptyClosed = cardSegments("$open\n$close").single()
        assertFalse(emptyClosed.open)
        assertNull(emptyClosed.parse())
    }

    @Test fun streamingTailCommitsOnlyWholeLinesWithoutReopeningEarlierCards() {
        val prefix = fenced(first) + "\n正文\n$open\n$first\n"
        for (length in 0..append.length) {
            val tail = append.take(length)
            val parts = cardSegments(prefix + tail)
            assertEquals(listOf(true, false, true), parts.map { it.card })
            assertEquals(listOf(false, false, true), parts.map { it.open })
            assertFalse(requireNotNull(parts.first().parse(live = true)).incomplete)
            assertEquals("正文\n", parts[1].text)
            assertEquals("$first\n$tail", parts.last().text)
            val pending = requireNotNull(parts.last().parse(live = true))
            assertTrue(pending.incomplete)
            assertEquals("开始", pending.body())
        }
        for (suffix in listOf("", "`", "``", close)) {
            val last = cardSegments(prefix + append + "\n" + suffix).last()
            val card = requireNotNull(last.parse(live = true))
            assertEquals(suffix != close, last.open)
            assertEquals(last.open, card.incomplete)
            assertEquals("开始 → 完成 🎉", card.body())
        }
    }

    @Test fun invalidPartialOperationIsNotSilentlyAcceptedAfterStreamEnds() {
        val source = "$open\n$first\n" + append.dropLast(1)
        val part = cardSegments(source).single()
        assertEquals("开始", requireNotNull(part.parse(live = true)).body())
        assertNull(part.parse(live = false))
        val committedBadLine = cardSegments("$source\n").single()
        assertNull(committedBadLine.parse(live = true))
    }

    @Test fun onlyTheActiveCardSeesCommittedOperations() {
        val reply = StreamingReply()
        val prefix = "介绍\n$open\n"
        val before = prefix + first + "\n"
        for (length in 0..append.length) {
            reply.text = before + append.take(length)
            assertEquals(prefix, reply.timeline)
            assertEquals(first + "\n", reply.openCard.value)
        }
        reply.text += "\n"
        assertEquals("$first\n$append\n", reply.openCard.value)
        for (text in listOf("正文", before + close, before + close + "\n回复",
            "````text\n$open\nplaintext", "正文内的 $open 示例")) {
            reply.text = text
            assertEquals(text, reply.timeline)
            assertNull(reply.openCard.value)
        }
    }

    @Test fun streamingInSingleCharactersHandlesClosuresAndNewCardOrPrefixReplacements() {
        val reply = StreamingReply()
        val message = fenced(first) + "\n说明\n$open\n$first\n$append\n"
        message.forEach { reply.text += it }
        assertEquals(fenced(first) + "\n说明\n$open\n", reply.timeline)
        assertEquals("$first\n$append\n", reply.openCard.value)
        reply.text = "$open\npartial"
        assertEquals("", reply.openCard.value)
        reply.text = fenced(first)
        assertNull(reply.openCard.value)
        assertEquals(fenced(first), reply.timeline)
        reply.text = ""
        assertEquals("", reply.timeline)
    }
}
