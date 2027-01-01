package dev.armyja.cindylite.ui

import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.tasks.Message
import org.junit.Assert.*
import org.junit.Test

private data class PreviewSample(
    val id: String,
    val markdown: String,
    val startsInCode: Boolean = false
)

private val shortPreviewSample = PreviewSample(
    id = "worker-preview-short",
    markdown = "短回报：示例核对通过，无需展开。"
)

private val longPreviewSample = PreviewSample(
    id = "worker-preview-long",
    markdown = buildString {
        append("【示例回报】核对完成。\n")
        append("包含 **加粗结论**、`inline_code` 与 [示例链接](https://example.invalid/report)。\n")
        append("- 列表项一：普通文字\n")
        append("- 列表项二：普通文字\n")
        append("- 列表项三：跨过收起第三行\n\n")
        repeat(90) { index ->
            append("第 ${index + 1} 节：仅用于离线验证长回报收起与展开时首行基线对齐。")
            append("这是跨过 1536 字分片边界的虚构说明文字，不包含真实账号或成员资料。\n")
        }
    }
)

private val previewSamples = listOf(shortPreviewSample, longPreviewSample)

class WorkerCardPreviewTest {
    @Test fun previewAndExpandedShareTheSameBodyTypographyAndBlockSpacing() {
        val style = MarkdownBodyTextStyle
        assertEquals(15.sp, style.fontSize)
        assertEquals(22.sp, style.lineHeight)
        assertEquals(0.sp, style.letterSpacing)
        assertEquals(FontWeight.Normal, style.fontWeight)
        assertEquals(FontStyle.Normal, style.fontStyle)
        assertEquals(5.dp, MarkdownBlockSpacing)
        assertEquals(3, WORKER_REPORT_PREVIEW_LINES)
    }

    @Test fun previewSliceBoundsLongTextAndKeepsLeadingMarkdown() {
        val short = "**加粗** 和 `inline_code`\n- 列表项"
        val full = markdownPreviewSlice(short)
        assertFalse(full.truncated)
        assertEquals(short, full.text)

        val withLeadingBlanks = "\n\n\n**加粗** 与 `code`\n第二行"
        val trimmed = markdownPreviewSlice(withLeadingBlanks)
        assertFalse(trimmed.truncated)
        assertEquals("**加粗** 与 `code`\n第二行", trimmed.text)
        // A whitespace-only line is content inside a Markdown prose block, not an empty
        // separator; keep it so the first visual line matches expanded rendering.
        val spaced = markdownPreviewSlice("  \n**加粗**")
        assertEquals("  \n**加粗**", spaced.text)

        val long = buildString {
            append("首行：**加粗** 与 `inline_code`\n")
            repeat(80) { append("第 ${it + 1} 行：用于跨过预览上限的虚构文字。\n") }
        }
        val slice = markdownPreviewSlice(long)
        assertTrue(slice.truncated)
        assertTrue(slice.text.length <= WORKER_CARD_PREVIEW_MAX_CHARS)
        assertTrue(slice.text.lines().size <= WORKER_CARD_PREVIEW_MAX_SOURCE_LINES + 1)
        assertTrue(slice.text.startsWith("首行：**加粗** 与 `inline_code`\n"))
        assertTrue(long.startsWith(slice.text))
        assertTrue(slice.text.endsWith("\n"))
        val parsed = markdownBlocks(slice.text, false)
        assertEquals(1, parsed.size)
        assertTrue(parsed.single() is Block.Prose)

        val oneLine = "x".repeat(WORKER_CARD_PREVIEW_MAX_CHARS * 2)
        val oneSlice = markdownPreviewSlice(oneLine)
        assertTrue(oneSlice.truncated)
        assertEquals(WORKER_CARD_PREVIEW_MAX_CHARS, oneSlice.text.length)

        val manyShort = (1..60).joinToString("\n") { "第${it}行" }
        val lineSlice = markdownPreviewSlice(manyShort)
        assertTrue(lineSlice.truncated)
        assertEquals(WORKER_CARD_PREVIEW_MAX_SOURCE_LINES,
            lineSlice.text.trimEnd('\n').lines().size)
        assertTrue(lineSlice.text.startsWith("第1行\n第2行"))
    }

    @Test fun previewSliceSkipsOnlyBlankPrefixAndPreservesCodeAndSurrogates() {
        val blank = "\n \n\t\n"
        val blankSlice = markdownPreviewSlice(blank)
        assertFalse(blankSlice.truncated)
        assertTrue(markdownBlocks(blankSlice.text, false).isEmpty())

        val code = "    indented first\nsecond"
        assertEquals(MarkdownPreviewSlice(code, false), markdownPreviewSlice(code))

        val inCode = "\n\n  code line\nnext"
        assertEquals(MarkdownPreviewSlice("\n\n  code line\nnext", false),
            markdownPreviewSlice(inCode, startsInCode = true))

        val emoji = "a".repeat(9) + "\uD83D\uDE00" + "b".repeat(100)
        val cut = markdownPreviewSlice(emoji, maxChars = 10)
        assertTrue(cut.truncated)
        assertFalse(cut.text.last().isHighSurrogate())
        assertEquals("aaaaaaaaa", cut.text)
    }

    @Test fun previewSliceMatchesRealMarkdownBlocksForLeadingLines() {
        val markdown = "第一段 **加粗** 与 `inline_code`\n第二行\n\n- 列表项一\n- 列表项二"
        val fullBlocks = markdownBlocks(markdown, false)
        // A blank line and following bullets belong to the same prose block. Inserting
        // an extra block would add the 5 dp inter-block gap during expansion.
        assertEquals(listOf(Block.Prose(markdown)), fullBlocks)
        val slice = markdownPreviewSlice(markdown)
        assertFalse(slice.truncated)
        assertEquals(fullBlocks, markdownBlocks(slice.text, false))
        assertTrue(slice.text.contains("第二行\n\n- 列表项一"))
        val mixed = markdown + "\n```txt\nline\n```"
        val mixedBlocks = markdownBlocks(mixed, false)
        assertEquals(2, mixedBlocks.size)
        assertEquals(Block.Prose(markdown), mixedBlocks.first())
        assertTrue(mixedBlocks.last() is Block.Code)
        assertEquals(mixedBlocks, markdownBlocks(markdownPreviewSlice(mixed).text, false))

        // A long fenced block keeps the real parsed leading block and ignores stray leading
        // empty lines even when the preview source is bounded.
        val fenced = "\n\n```txt\n" + (1..60).joinToString("\n") { "code line $it" } + "\n```"
        val fencedSlice = markdownPreviewSlice(fenced)
        assertTrue(fencedSlice.truncated)
        val fencedBlocks = markdownBlocks(fencedSlice.text, false)
        val fullFenced = markdownBlocks(fenced, false).first()
        assertTrue(fencedBlocks.first() is Block.Code)
        assertEquals((fullFenced as Block.Code).lang, (fencedBlocks.first() as Block.Code).lang)
        assertTrue((fencedBlocks.first() as Block.Code).value.startsWith("code line 1\ncode line 2"))
    }

    @Test fun offlineLongAndShortSamplesCoverWholePreviewSlices() {
        assertEquals(previewSamples.size, previewSamples.map { it.id }.distinct().size)
        assertEquals(2, previewSamples.size)
        assertTrue(shortPreviewSample.markdown.isNotBlank())
        assertFalse(markdownPreviewSlice(shortPreviewSample.markdown).truncated)
        val long = longPreviewSample
        assertTrue(long.markdown.length > 1536)
        assertTrue(long.markdown.length > WORKER_CARD_PREVIEW_MAX_CHARS)
        val slice = markdownPreviewSlice(long.markdown, long.startsInCode)
        assertTrue(slice.truncated)
        assertTrue(slice.text.contains("**加粗结论**"))
        assertTrue(slice.text.contains("`inline_code`"))
        assertTrue(slice.text.contains("- 列表项一"))
        val rest = long.markdown.substring(slice.text.length)
        assertTrue(rest.isNotEmpty())
        assertFalse(long.markdown.contains("armyja"))
        val blocks = markdownBlocks(slice.text, false)
        val fullBlocks = markdownBlocks(long.markdown, false)
        assertTrue(blocks.isNotEmpty())
        assertEquals((fullBlocks.first() as Block.Prose).value.take(30),
            (blocks.first() as Block.Prose).value.take(30))
    }

    @Test fun splitReportPreviewUsesFullTextAndSharedBlocks() {
        val report = buildString {
            append("【报告开始】\n")
            append("- 第一项 `inline`\n")
            repeat(90) { append("第 ${it + 1} 行：用于跨过 1536 字分片边界并保持同一 Markdown 块。\n") }
        }
        assertTrue(report.length > 1536)

        // Split with the production chunking budget and reconstruct using the report helper.
        val parts = mutableListOf<Part>()
        parts.splitMessage(Message("split-report", "worker", report, 1_000L), report, maxChars = 1536)
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.role == "worker" })
        assertEquals(report, workerReportFragments(report, parts).joinToString("") { it.text })

        val slice = markdownPreviewSlice(report)
        assertTrue(slice.truncated)
        assertTrue(report.startsWith(slice.text))
        val blocks = markdownBlocks(slice.text, false)
        assertTrue(blocks.isNotEmpty())
        assertEquals(1, blocks.size)
        assertTrue(blocks.first() is Block.Prose)
        // Preview and expanded parse the same fullText; fragment splitting must not add a new
        // Markdown column or an extra 5dp block gap between fragments.
        val fullBlocks = markdownBlocks(report, false)
        assertEquals(1, fullBlocks.size)
        assertEquals((fullBlocks.first() as Block.Prose).value.take(30),
            (blocks.first() as Block.Prose).value.take(30))
    }
}
