package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.visibleMessages
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TaskGalleryTest : LocalizedTest() {
    private val image = "cindy-media://blobs/" + "a".repeat(64) + ".png"
    private val use = JSONObject().put("role", "tool_use").put("id", "tool")
        .put("content", JSONObject().put("toolName", "imagegen")).put("toolUseId", "use")
    private val result = JSONObject().put("role", "tool_result").put("id", "result")
        .put("toolUseId", "use").put("content", JSONObject().put("ok", true)
            .put("text", "description".repeat(1000))
            .put("native_image_delivery", JSONObject().put("state", "stored"))
            .put("xdt_image_url", image).toString())

    private fun render(messages: List<Message>, open: Boolean = false) = historyParts(
        messages, if (open) setOf("tools/tool") else emptySet(),
        MessageSlices<Part>().update(messages) { row -> buildList { addParts(row) } }
    ).asReversed()

    @Test fun photosAreOutsideTheCollapsedToolRunAndDoNotDependOnThe8kSummary() {
        val rows = visibleMessages(listOf(use, result))
        assertTrue(rows.single().tool!!.result!!.partial)
        assertEquals(listOf("tools", "pictures"), render(rows).map { it.role })
        val expanded = render(rows, true)
        assertEquals(listOf("tools", "tool", "pictures"), expanded.map { it.role })
        assertEquals("tool", expanded.last().pictureOwner)
        assertEquals(listOf(image), expanded.last().taskPictures)
        assertEquals(render(rows).last().key, expanded.last().key)
    }

    @Test fun apkAndPdfStayInReadingOrderOutsideCollapsedAndExpandedTools() {
        use.getJSONObject("content").put("toolName", "mcp__cindy__call_tool")
            .put("input", JSONObject().put("name", "deliver_files").put("args", JSONObject()))
        val files = org.json.JSONArray()
        for (name in listOf("build.apk", "guide.pdf")) files.put(JSONObject()
            .put("url", "xdt-file://open?path=%2Ffiles%2F$name").put("size", 1024))
        result.put("content", JSONObject().put("ok", true).put("xdt_delivered_files", files).toString())
        val rows = visibleMessages(listOf(use, result))
        val collapsed = render(rows)
        assertEquals(listOf("tools", "file", "file"), collapsed.map { it.role })
        assertEquals(listOf("build.apk", "guide.pdf"), collapsed.mapNotNull { it.delivery?.name })
        assertEquals(collapsed.drop(1), render(rows, true).drop(2))
        assertEquals(3, collapsed.distinctBy { it.key }.size)
    }

    @Test fun answerOwnsImageInItsTurnAndTheNextTurnCanShowItAgain() {
        val answer = JSONObject().put("role", "assistant").put("id", "reply").put("content", "看图 ![图]($image)")
        val rows = visibleMessages(listOf(use, result, answer))
        val parts = render(rows)
        assertEquals(listOf("tools", "assistant", "pictures"), parts.map { it.role })
        assertEquals("看图", parts[1].text)
        assertEquals("reply", parts.last().pictureOwner)
        val newer = rows.first().copy(id = "tool2")
        assertEquals(2, render(rows + Message("next", "user", "next", 0) + newer)
            .count { it.taskPictures.isNotEmpty() })
    }

    @Test fun failedToolsAndUserSuppliedReferencesDoNotStartTransfers() {
        val typed = JSONObject().put("role", "user").put("id", "text").put("content", "![x]($image)")
        result.put("agentMeta", JSONObject().put("toolResultIsError", true))
        val rows = visibleMessages(listOf(typed, use, result))
        assertTrue(render(rows).none { it.taskPictures.isNotEmpty() })
    }

    @Test fun noBlankBubbleOrMissingMediaForImageOnlyMessages() {
        val answer = JSONObject().put("role", "assistant").put("id", "photo")
            .put("content", JSONObject().put("type", "output_image").put("url", image))
        val photos = render(visibleMessages(listOf(answer)))
        assertEquals(listOf(image), photos.single().taskPictures)
    }
}
