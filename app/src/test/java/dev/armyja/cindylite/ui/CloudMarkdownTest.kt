package dev.armyja.cindylite.ui

import dev.armyja.cindylite.im.CHAT_MARKDOWN
import dev.armyja.cindylite.im.MAX_CHAT_MARKDOWN
import dev.armyja.cindylite.tasks.TaskAttachment
import org.junit.Assert.*
import org.junit.Test

class CloudMarkdownTest {
    private fun file(text: String) = TaskAttachment("AGENTS.md", CHAT_MARKDOWN, text.toByteArray())

    @Test fun rendersTableAndFencedCardSourceAsDataWithoutConstructingActions() {
        val source = "# 说明\n\nA | B\n---|---\n1 | 2\n\n```cindy-ui\n" +
            """{"version":1,"seq":1,"op":"create","id":"test","kind":"button","props":{"send":"x"}}""" +
            "\n```\n"
        val parts = checkNotNull(file(source).documentParts("AGENTS.md"))
        assertTrue(parts.all { it.card == null && it.fullText == source })
        val blocks = parts.flatMap { markdownBlocks(it.text, it.startsInCode) }
        assertEquals(listOf("A", "B"), blocks.filterIsInstance<Block.Grid>().single().columns)
        assertEquals("cindy-ui", blocks.filterIsInstance<Block.Code>().single().lang)
    }

    @Test fun preservesLongFencesAndOriginalTextForSelection() {
        val text = "```kotlin\n" + "println(42)\n".repeat(500) + "```\n"
        val parts = checkNotNull(file(text).documentParts("AGENTS.md"))
        assertTrue(parts.size > 2)
        assertTrue(parts[1].startsInCode)
        assertTrue(parts.all { it.fullText == text && it.card == null })
    }

    @Test fun rejectsDifferentOriginalsEmptyDescriptorsAndOverLimitFiles() {
        val document = file("content")
        assertNull(document.documentParts("other.md"))
        assertNull(document.copy(mime = "text/html").documentParts("AGENTS.md"))
        assertNull(file("").documentParts("AGENTS.md"))
        assertNull(file("a".repeat(MAX_CHAT_MARKDOWN + 1)).documentParts("AGENTS.md"))
    }
}
