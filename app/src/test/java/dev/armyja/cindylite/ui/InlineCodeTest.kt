package dev.armyja.cindylite.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.*
import org.junit.Test

class InlineCodeTest {
    private fun render(line: String, links: MutableList<String> = mutableListOf()): AnnotatedString =
        buildAnnotatedString {
            appendMarkdownLine(line, inlineCodeStyle(Color.Gray)) { token ->
                links += token.value
                append(token.webLink()?.label ?: token.value)
            }
        }

    @Test fun codeInStrongRetainsWeightAndDoesNotCoverSelections() {
        val body = render("先 **执行 `git status` 再看 `a*b`**。")
        assertEquals("先 执行 git status 再看 a*b。", body.text)
        val bold = body.spanStyles.single { it.item.fontWeight == FontWeight.Bold }
        val literals = body.spanStyles.filter { it.item.fontFamily == FontFamily.Monospace }
        assertEquals(listOf("git status", "a*b"), literals.map { body.text.substring(it.start, it.end) })
        for (literal in literals) {
            assertTrue(literal.start >= bold.start && literal.end <= bold.end)
            assertNull(literal.item.fontWeight)
            assertEquals(Color.Unspecified, literal.item.background)
            assertEquals(Color.Gray, literal.item.color)
        }
    }

    @Test fun allDelimitersInsideCodeStayLiteralAndUrlsInsideCodeAreInert() {
        val links = mutableListOf<String>()
        val body = render("**`x**y` [文档](https://example.org) `https://example.org`** __`a_b`__ ~~`x~y`~~", links)
        assertEquals("x**y 文档 https://example.org a_b x~y", body.text)
        assertEquals(listOf("[文档](https://example.org)"), links)
        assertEquals(4, body.spanStyles.count { it.item.fontFamily == FontFamily.Monospace })
        assertEquals("**literal**", render("`**literal**`").text)
        assertEquals("echo `ok` now", render("**``echo `ok` now``**").text)
    }

    @Test fun streamingAndOrdinaryQuotesPreserveUserText() {
        val input = "前 **运行 `ls -la`** 后"
        for (i in 0..input.length) render(input.take(i))
        assertEquals("前 运行 ls -la 后", render(input).text)
        assertEquals("前 **运行 `ls", render("前 **运行 `ls").text)
        assertEquals("'git status' 和 don’t", render("'git status' 和 don’t").text)
        assertEquals("a + b", render("`a + b`").text)
        assertEquals("`a`", (markdownBlocks("```txt\n`a`\n```", false).single() as Block.Code).value)
    }

    @Test fun chunkBoundaryDoesNotFreezeHalfAnInlineLiteralOrItsStrongWrapper() {
        val token = "**执行 `a*b` 并确认**"
        for (cut in 1 until token.length) {
            val prefix = "甲".repeat(768 - cut)
            val stream = StreamChunks()
            stream.update(prefix + token.take(cut + 1))
            val result = stream.update(prefix + token + "。").asReversed()
            assertEquals(prefix + token + "。", result.joinToString("") { it.text })
            assertEquals(prefix + "执行 a*b 并确认。", result.joinToString("") { render(it.text).text })
        }
        assertEquals(768, inlineBoundary("`" + "x".repeat(9000), 0, 768))
    }
}
