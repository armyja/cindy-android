package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.Message
import org.junit.Assert.*
import org.junit.Test

class WorkerReportTest : LocalizedTest() {
    private fun renderMessages(messages: List<Message>): List<Part> {
        val slices = MessageSlices<Part>().update(messages) { row -> buildList { addParts(row) } }
        return historyParts(messages, emptySet(), slices).asReversed()
    }

    private fun longReport(): String = buildString {
        append("【报告开始 · 林澈】\n")
        append("核对人：林澈；协作人：周岚、许知遥。\n")
        repeat(18) { index ->
            append("第 ${index + 1} 节：林澈核对实现，周岚补充测试，许知遥确认界面折叠与搜索文字命中。")
            append("这是用于跨过 1536 字分片边界的完整说明文字。\n")
        }
        append("长单行：").append("连续说明".repeat(180)).append('\n')
        append("【报告结束 · 林澈】")
    }

    @Test fun longWorkerReportOwnsEverySplitPartInOneStablePreviewItem() {
        val text = longReport()
        assertTrue(text.length > 1536)
        assertTrue(text.startsWith("【报告开始 · 林澈】"))
        assertTrue(text.endsWith("【报告结束 · 林澈】"))
        val message = Message("report-long", "worker", text, 1_000L,
            clientId = "client-report", author = "Worker · 林澈")

        val split = mutableListOf<Part>()
        split.addParts(message)
        assertTrue(split.size > 1)
        assertTrue(split.all { it.role == "worker" && it.card == null && it.author == "Worker · 林澈" })

        val history = renderMessages(listOf(message))
        assertEquals(1, history.size)
        val report = history.single()
        assertEquals("report-long/0", report.key)
        assertEquals(split.first().key, report.key)
        assertEquals("worker", report.role)
        assertEquals("Worker · 林澈", report.author)
        assertEquals(text, report.fullText)
        assertEquals(text, report.text)
        assertEquals(split.size, report.reportParts.size)
        // splitMessage may consume the newline at a split boundary; recover it from offsets.
        var previousEnd = 0
        var sawNewlineGap = false
        for (part in report.reportParts) {
            assertEquals(text.substring(part.offset, part.offset + part.text.length), part.text)
            val gap = text.substring(previousEnd, part.offset)
            assertTrue(gap.all { it == '\n' })
            if (gap.isNotEmpty()) sawNewlineGap = true
            previousEnd = part.offset + part.text.length
        }
        assertTrue(sawNewlineGap)
        assertEquals("", text.substring(previousEnd).trimEnd('\n'))
        assertEquals(text, workerReportJoinedText(text, report.reportParts))
        val fragments = workerReportFragments(text, report.reportParts)
        assertEquals(text, fragments.joinToString("") { it.text })
        assertTrue(fragments.first().text.startsWith("【报告开始 · 林澈】"))
        assertNull(report.card)
        assertEquals(3, WORKER_REPORT_PREVIEW_LINES)
    }

    @Test fun longLeadTaskBriefKeepsEverySplitPartOnceAndPreservesLeadIdentity() {
        val text = buildString {
            append("【Lead 任务】\n")
            repeat(20) { index ->
                append("第 ${index + 1} 条：请核对这条 Lead 派发给 Worker 的长任务说明，保持展开、收起与搜索命中。")
                append("连续任务说明文字用于跨过 1536 字分片边界。\n")
            }
            append("长单行：").append("任务细节".repeat(200)).append('\n')
            append("【任务结束】")
        }
        assertTrue(text.length > 1536)
        val message = Message("lead-long", "lead", text, 1_000L,
            clientId = "lead-client", author = "Lead")

        val split = mutableListOf<Part>()
        split.addParts(message)
        assertTrue(split.size > 1)
        assertTrue(split.all { it.role == "lead" && it.card == null && it.author == "Lead" })

        val history = renderMessages(listOf(message))
        assertEquals(1, history.size)
        val brief = history.single()
        assertEquals("lead-long/0", brief.key)
        assertEquals("lead", brief.role)
        assertEquals("Lead", brief.author)
        assertEquals(text, brief.fullText)
        assertEquals(text, brief.text)
        assertEquals(split.size, brief.reportParts.size)
        assertEquals(text, workerReportJoinedText(text, brief.reportParts))
        assertEquals(text, workerReportFragments(text, brief.reportParts).joinToString("") { it.text })
        assertNull(brief.card)

        val blankAuthor = renderMessages(listOf(Message("lead-blank", "lead", "短任务", 2_000L))).single()
        assertEquals("Lead", blankAuthor.author)
        assertEquals("lead", blankAuthor.role)
    }

    @Test fun leadSearchRevealAndRoleGateNeverPromoteOrdinaryMessages() {
        val text = longReport()
        val lead = Message("lead-search", "lead", text, 1_000L, author = "Lead")
        val user = Message("user-search", "user", text, 2_000L)
        val assistant = Message("assistant-search", "assistant", text, 3_000L)
        assertTrue(isCollapsibleReportRole("worker"))
        assertTrue(isCollapsibleReportRole("lead"))
        assertFalse(isCollapsibleReportRole("user"))
        assertFalse(isCollapsibleReportRole("assistant"))
        assertEquals("lead-search", workerReportRevealId(lead, "【报告结束"))
        assertNull(workerReportRevealId(user, "【报告结束"))
        assertNull(workerReportRevealId(assistant, "【报告结束"))
        assertNull(workerReportRevealId(lead, "没有命中"))
        assertNull(workerReportRevealId(lead, null))

        val history = renderMessages(listOf(lead, user, assistant))
        val leadBrief = history.single { it.key == "lead-search/0" }
        assertEquals("lead", leadBrief.role)
        assertEquals("Lead", leadBrief.author)
        assertEquals(history.indexOfFirst { it.key == "lead-search/0" },
            history.matchingPart("lead-search", "【报告结束"))
        val userParts = history.filter { it.role == "user" }
        assertTrue(userParts.size > 1)
        assertTrue(userParts.all { it.reportParts.isEmpty() && it.card == null })
        assertTrue(history.filter { it.role == "assistant" }.all { it.reportParts.isEmpty() })
    }

    @Test fun shortReportAndOrdinaryMessagesKeepTheirRolesAndDoNotBecomeCards() {
        val short = Message("report-short", "worker", "短报告 · 周岚：测试通过。", 1_000L,
            clientId = "short-client", author = "Worker · 周岚")
        val user = Message("user-1", "user", "普通用户消息", 2_000L, clientId = "user-client")
        val assistant = Message("assistant-1", "assistant", "普通回复", 3_000L)
        val history = renderMessages(listOf(short, user, assistant))
        assertEquals(listOf("worker", "user", "assistant"), history.map { it.role })
        val report = history.first()
        assertEquals(1, report.reportParts.size)
        assertEquals("Worker · 周岚", report.author)
        assertNull(report.card)
        assertEquals("普通用户消息", history[1].text)
        assertNull(history[1].card)
        assertEquals("普通回复", history[2].text)
    }

    @Test fun expansionIsStablePerMessageAndSearchRevealsTheMatchedReportBody() {
        val text = longReport()
        assertTrue(workerReportExpanded(emptyMap(), "report-long", "【报告结束", text, overflow = true))
        assertTrue(workerReportExpanded(emptyMap(), "report-long", null, text, overflow = true, revealed = true))
        assertFalse(workerReportExpanded(emptyMap(), "report-short", null, text, overflow = false, revealed = true))
        assertFalse(workerReportExpanded(emptyMap(), "report-long", "【报告结束", text, overflow = false))
        assertFalse(workerReportExpanded(emptyMap(), "report-long", "没有命中", text, overflow = true))
        val expanded = setWorkerReportExpanded(emptyMap(), "report-long", true)
        assertTrue(workerReportExpanded(expanded, "report-long", null, text, overflow = false))
        assertFalse(workerReportExpanded(expanded, "report-other", null, text, overflow = false))
        val collapsed = setWorkerReportExpanded(expanded, "report-long", false)
        assertTrue(expanded.getValue("report-long"))
        assertFalse(collapsed.getValue("report-long"))
        assertFalse(workerReportExpanded(collapsed, "report-long", "【报告结束", text, overflow = true))

        val message = Message("report-long", "worker", text, 1_000L, author = "Worker · 林澈")
        val history = renderMessages(listOf(message))
        val index = history.matchingPart("report-long", "【报告结束 · 林澈】")
        assertEquals(0, index)
        assertEquals("worker", history[index].role)
        assertTrue(history[index].text.contains("【报告结束 · 林澈】"))
    }

    @Test fun cardTopVisibilityUsesTopEdgeNotReversedOffsetBottom() {
        val viewportStart = -24
        val viewportEnd = 804
        // Reverse layout offset is the card bottom; a positive bottom can still have its top off-screen.
        assertFalse(cardTopVisible(
            itemOffset = 200, itemSize = 1200,
            viewportStartOffset = viewportStart, viewportEndOffset = viewportEnd
        ))
        // A negative offset can still have its top inside the viewport at the bottom edge.
        assertTrue(cardTopVisible(
            itemOffset = -500, itemSize = 1200,
            viewportStartOffset = viewportStart, viewportEndOffset = viewportEnd
        ))
        assertTrue(cardTopVisible(
            itemOffset = 300, itemSize = 120,
            viewportStartOffset = viewportStart, viewportEndOffset = viewportEnd
        ))
        assertFalse(cardTopVisible(
            itemOffset = -1000, itemSize = 500,
            viewportStartOffset = viewportStart, viewportEndOffset = viewportEnd
        ))
        assertFalse(cardTopVisible(
            itemOffset = 800, itemSize = 120,
            viewportStartOffset = viewportStart, viewportEndOffset = viewportEnd
        ))
        // A card top just past the viewport end is outside the visible range.
        assertFalse(cardTopVisible(
            itemOffset = 705, itemSize = 100,
            viewportStartOffset = viewportStart, viewportEndOffset = viewportEnd
        ))
    }

    @Test fun cardScrollAnchorUsesStableNeighborAndKeepsCollapsedCardVisible() {
        // Expanding anchors the stable item above in the reversed list in the same state update.
        val expand = cardScrollAnchor(
            infoIndex = 5, infoOffset = 465, infoSize = 120,
            totalItems = 20, expanded = true, topVisible = true
        )
        assertEquals(CardScrollAnchor(index = 6, offset = -(465 + 120)), expand)
        // The oldest card can use the stable end anchor item.
        val oldest = cardScrollAnchor(
            infoIndex = 18, infoOffset = 200, infoSize = 90,
            totalItems = 20, expanded = true, topVisible = true
        )
        assertEquals(CardScrollAnchor(index = 19, offset = -290), oldest)
        // Collapsing while the header is visible locks the same top edge.
        val collapseTop = cardScrollAnchor(
            infoIndex = 5, infoOffset = 465, infoSize = 1200,
            totalItems = 20, expanded = false, topVisible = true
        )
        assertEquals(CardScrollAnchor(index = 6, offset = -(465 + 1200)), collapseTop)
        // Collapsing from the middle/end where the title is off-screen brings the same card into view.
        val collapseOffscreen = cardScrollAnchor(
            infoIndex = 5, infoOffset = -300, infoSize = 1200,
            totalItems = 20, expanded = false, topVisible = false
        )
        assertEquals(CardScrollAnchor(index = 5, offset = 0), collapseOffscreen)
        // Short list: only one real card plus the stable end anchor.
        val shortList = cardScrollAnchor(
            infoIndex = 0, infoOffset = 0, infoSize = 80,
            totalItems = 2, expanded = true, topVisible = true
        )
        assertEquals(CardScrollAnchor(index = 1, offset = -80), shortList)
        // Index clamping keeps paging/streaming totals safe at the boundary.
        val clipped = cardScrollAnchor(
            infoIndex = 19, infoOffset = 10, infoSize = 20,
            totalItems = 20, expanded = true, topVisible = true
        )
        assertEquals(CardScrollAnchor(index = 19, offset = -30), clipped)
    }

    @Test fun workerReportWithEmbeddedCardMarkupStaysReadOnlyText() {
        val cardText = "报告开始\n```cindy-ui\n{\"version\":1,\"seq\":1,\"op\":\"create\"}\n```\n报告结束"
        val message = Message("report-card", "worker", cardText, 1_000L, author = "Worker · 许知遥")
        val history = renderMessages(listOf(message))
        val report = history.single()
        assertNull(report.card)
        assertTrue(report.reportParts.all { it.card == null })
        assertEquals(cardText, workerReportJoinedText(cardText, report.reportParts))
    }
}
