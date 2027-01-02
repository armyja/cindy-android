package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.AnswerNode
import dev.armyja.cindylite.tasks.MAX_CARD_MEDIA_CLIPS
import dev.armyja.cindylite.tasks.MAX_CARD_MEDIA_IMAGES
import dev.armyja.cindylite.tasks.MAX_CARD_MEDIA_SVGS
import dev.armyja.cindylite.tasks.MAX_CARD_MEDIA_TOTAL
import dev.armyja.cindylite.tasks.TaskAttachment
import dev.armyja.cindylite.tasks.answerSource
import dev.armyja.cindylite.tasks.cardHasMedia
import dev.armyja.cindylite.tasks.renderableCard
import dev.armyja.cindylite.tasks.renderableRepeat
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AnswerMediaNodeTest : LocalizedTest() {
    @Test fun unifiedAnswerSourceRejectsNewlinesControlCharsAndBadSchemes() {
        assertEquals(
            "cindy-media://blobs/abc.png",
            answerSource("  CINDY-MEDIA://blobs/abc.png  ")
        )
        assertEquals(
            "https://example.com/a.mp4",
            answerSource("HTTPS://example.com/a.mp4")
        )
        assertEquals("assets/screen.png", answerSource("assets/screen.png"))
        assertEquals("""C:\work\shot.png""", answerSource("""C:\work\shot.png"""))

        for (bad in listOf(
            null, "", "   ", 42,
            "\nassets/a.png",
            "assets/a.png\n",
            "\r\nhttps://example.com/a.png",
            "https://example.com/a\nb.png",
            "https://example.com/a\u202Eb.png",
            "javascript:alert(1)",
            "data:image/png;base64,AAAA",
            "content://media/external/1",
            "blob:https://example.com/1",
            "https://example.com/" + "a".repeat(2050)
        )) {
            assertNull("expected null for $bad", answerSource(bad))
        }
    }

    @Test fun externalAndMismatchedSchemesFailNonRetryably() {
        assertEquals(AnswerImageFailure.INVALID_SOURCE, resolveAnswerMediaFailure("image", null))
        assertEquals(
            AnswerImageFailure.EXTERNAL_UNSUPPORTED,
            resolveAnswerMediaFailure("image", "https://example.com/a.png")
        )
        assertEquals(
            AnswerImageFailure.EXTERNAL_UNSUPPORTED,
            resolveAnswerMediaFailure("video", "http://example.com/a.mp4")
        )
        assertEquals(
            AnswerImageFailure.EXTERNAL_UNSUPPORTED,
            resolveAnswerMediaFailure("image", "file:///tmp/a.png")
        )
        assertEquals(
            AnswerImageFailure.EXTERNAL_UNSUPPORTED,
            resolveAnswerMediaFailure("image", "cindy-remote-media://host/a.png")
        )
        assertEquals(
            AnswerImageFailure.EXTERNAL_UNSUPPORTED,
            resolveAnswerMediaFailure("image", "xdt-image://session/a.png")
        )
        assertEquals(
            AnswerImageFailure.EXTERNAL_UNSUPPORTED,
            resolveAnswerMediaFailure("audio", "xdt-video://session/a.mp4")
        )
        assertEquals(AnswerImageFailure.NONE, resolveAnswerMediaFailure("image", "cindy-media://blobs/abc.png"))
        assertEquals(AnswerImageFailure.NONE, resolveAnswerMediaFailure("image", "samples/dash.webp"))
        assertEquals(AnswerImageFailure.NONE, resolveAnswerMediaFailure("video", "xdt-video://session/a.mp4"))
        assertEquals(AnswerImageFailure.NONE, resolveAnswerMediaFailure("audio", "xdt-audio://session/a.wav"))

        assertFalse(AnswerImageFailure.EXTERNAL_UNSUPPORTED.canRetry())
        assertFalse(AnswerImageFailure.INVALID_SOURCE.canRetry())
        assertFalse(AnswerImageFailure.UNAVAILABLE.canRetry())
        assertTrue(AnswerImageFailure.LOAD_FAILED.canRetry())
    }

    @Test fun dynamicSourceIsDetectedOnlyForObjectsAndArrays() {
        assertTrue(isDynamicMediaSource(JSONObject().put("ref", "img")))
        assertTrue(isDynamicMediaSource(JSONArray().put("concat")))
        assertFalse(isDynamicMediaSource("assets/a.png"))
        assertFalse(isDynamicMediaSource(null))
    }

    @Test fun cardAndRepeatMediaBudgetsBlockHugeCardsWhileAllowingNormalLayouts() {
        fun leaf(id: String, kind: String) = AnswerNode(id, kind, JSONObject(), emptyList())

        // Normal 2-image row
        assertTrue(renderableCard(listOf(leaf("i1", "image"), leaf("i2", "image"))))
        // OfflineAnswerMedia fixture shape: 4 image/annotate + 2 video/audio + 1 svg
        val offlineFixture = listOf(
            leaf("one", "image"), leaf("two", "image"),
            leaf("vector", "svg"),
            leaf("movie", "video"), leaf("quiet", "audio"),
            leaf("annotated", "annotate"), leaf("retry", "image")
        )
        assertTrue(cardHasMedia(offlineFixture))
        assertTrue(renderableCard(offlineFixture))
        assertFalse(cardHasMedia(listOf(leaf("t1", "text"), leaf("s1", "stat"))))

        // Over per-type and total budgets
        assertFalse(renderableCard(List(MAX_CARD_MEDIA_IMAGES + 1) { leaf("i$it", "image") }))
        assertFalse(renderableCard(List(MAX_CARD_MEDIA_CLIPS + 1) { leaf("v$it", "video") }))
        assertFalse(renderableCard(List(MAX_CARD_MEDIA_SVGS + 1) { leaf("s$it", "svg") }))
        assertFalse(renderableCard(
            List(MAX_CARD_MEDIA_IMAGES) { leaf("i$it", "image") } +
                List(MAX_CARD_MEDIA_TOTAL - MAX_CARD_MEDIA_IMAGES + 1) { leaf("v$it", "video") }
        ))

        // Repeat media caps and remaining card budget
        val singleImage = listOf(leaf("i", "image"))
        assertTrue(renderableRepeat(singleImage, count = 4))
        assertFalse(renderableRepeat(singleImage, count = 7))
        assertFalse(renderableRepeat(singleImage, count = 4, remainingMedia = 2))
        assertFalse(renderableRepeat(listOf(leaf("v", "video")), count = 3))
    }

    @Test fun gridColumnsRespectMobileColumnsAndDefaultSideBySideForMedia() {
        fun node(kind: String, props: JSONObject, vararg children: String) =
            AnswerNode(
                id = "g",
                kind = kind,
                props = props,
                children = children.mapIndexed { i, childKind ->
                    AnswerNode("c$i", childKind, JSONObject(), emptyList())
                }
            )

        assertEquals(2, answerGridColumns(node("row", JSONObject(), "image", "image")))
        assertEquals(3, answerGridColumns(node("row", JSONObject(), "image", "svg", "video")))
        assertEquals(2, answerGridColumns(node("grid", JSONObject().put("columns", 2), "image", "image")))
        assertEquals(3, answerGridColumns(node("grid", JSONObject().put("columns", 4), "image", "image", "image")))
        assertEquals(1, answerGridColumns(node("grid", JSONObject().put("mobileColumns", 1).put("columns", 3), "image", "image")))
        assertEquals(2, answerGridColumns(node("row", JSONObject(), "stat", "stat")))
        assertEquals(1, answerGridColumns(node("row", JSONObject(), "text", "text")))
    }

    @Test fun annotateMarksFilterOutOfBoundsBoxesAndBrushPoints() {
        val raw = JSONArray()
            .put(JSONObject().put("id", "A1").put("type", "point").put("x", 0.2).put("y", 0.8))
            .put(JSONObject().put("id", "A2").put("type", "box").put("x", 0.1).put("y", 0.2).put("w", 0.4).put("h", 0.3))
            .put(JSONObject().put("id", "A3").put("type", "arrow").put("x", 0.1).put("y", 0.1).put("x2", 0.9).put("y2", 0.5))
            .put(
                JSONObject().put("id", "A4").put("type", "brush").put(
                    "points",
                    JSONArray().put(JSONArray().put(0.1).put(0.2)).put(JSONObject().put("x", 0.3).put("y", 0.4))
                )
            )
            // Invalid or out-of-bounds marks must be dropped.
            .put(JSONObject().put("id", "BAD1").put("type", "point").put("x", 1.5).put("y", 0.5))
            .put(JSONObject().put("id", "BAD2").put("type", "box").put("x", 0.8).put("y", 0.2).put("w", 0.3).put("h", 0.3))
            .put(JSONObject().put("id", "BAD3").put("type", "box").put("x", 0.1).put("y", 0.7).put("w", 0.3).put("h", 0.5))
            .put(JSONObject().put("id", "BAD4").put("type", "box").put("x", 0.1).put("y", 0.2).put("w", 0.0).put("h", 0.3))
            .put(
                JSONObject().put("id", "BAD5").put("type", "brush").put(
                    "points",
                    JSONArray().put(JSONArray().put(0.1).put(0.2)).put(JSONArray().put(1.2).put(0.4))
                )
            )
            .put(JSONObject().put("id", "BAD6").put("type", "unknown").put("x", 0.1).put("y", 0.2))
            .put(JSONObject().put("id", "a\nb").put("type", "point").put("x", 0.5).put("y", 0.5))

        val marks = parseAnnotateMarks(raw)
        assertEquals(5, marks.size)
        assertEquals("A1", marks[0].id)
        assertEquals("A2", marks[1].id)
        assertEquals("A3", marks[2].id)
        assertEquals("A4", marks[3].id)
        assertEquals(2, marks[3].points.size)
        assertEquals("", marks[4].id)
    }

    @Test fun loadedImageValidationEnforcesEightMibHardLimitAndFormat() {
        assertEquals(AnswerImageFailure.LOAD_FAILED, validateLoadedAnswerImage(null))
        assertTrue(AnswerImageFailure.LOAD_FAILED.canRetry())
        assertFalse(AnswerImageFailure.INVALID_SOURCE.canRetry())
        assertFalse(AnswerImageFailure.UNAVAILABLE.canRetry())

        val validPng = TaskAttachment("shot.png", "image/png", ByteArray(64) { 1 })
        assertEquals(AnswerImageFailure.NONE, validateLoadedAnswerImage(validPng))

        val wrongMime = TaskAttachment("doc.pdf", "application/pdf", ByteArray(64) { 1 })
        assertEquals(AnswerImageFailure.UNSUPPORTED_FORMAT, validateLoadedAnswerImage(wrongMime))
        assertFalse(AnswerImageFailure.UNSUPPORTED_FORMAT.canRetry())

        val oversized = TaskAttachment("huge.png", "image/png", ByteArray(TaskAttachment.MAX_BYTES + 1))
        assertEquals(AnswerImageFailure.TOO_LARGE, validateLoadedAnswerImage(oversized))
        assertFalse(AnswerImageFailure.TOO_LARGE.canRetry())
    }

    @Test fun answerMediaResourcesMatchBetweenChineseAndEnglish() {
        val zh = resources("values")
        val en = resources("values-en")
        val zhAm = zh.keys.filter { it.startsWith("am_") }.toSet()
        val enAm = en.keys.filter { it.startsWith("am_") }.toSet()
        assertTrue(zhAm.isNotEmpty())
        assertEquals(zhAm, enAm)
    }
}
