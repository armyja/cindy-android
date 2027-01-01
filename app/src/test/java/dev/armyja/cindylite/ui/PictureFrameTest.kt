package dev.armyja.cindylite.ui

import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.im.chatLine
import dev.armyja.cindylite.tasks.PictureSize
import dev.armyja.cindylite.tasks.pictureSizes
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PictureFrameTest : LocalizedTest() {
    @Test fun longWideAndSquareFitWithoutCrop() {
        assertEquals(PictureFrame(240.dp, 120.dp), pictureFrame(PictureSize.of(1200, 600), 240.dp, 200.dp))
        assertEquals(PictureFrame(100.dp, 200.dp), pictureFrame(PictureSize.of(600, 1200), 240.dp, 200.dp))
        assertEquals(PictureFrame(72.dp, 72.dp), pictureFrame(PictureSize.of(1024, 1024), 124.dp, 72.dp))
        assertEquals(12.dp, pictureFrame(PictureSize.of(2000, 100), 240.dp, 200.dp).height)
        assertEquals(72.dp, pictureFrame(null, 124.dp, 72.dp).height)
    }

    @Test fun dimensionsRejectInvalidNumbersAndExcessiveAreas() {
        assertNull(PictureSize.of(1, -2))
        assertNull(PictureSize.of(Double.NaN, 9))
        assertNull(PictureSize.of(100_000, 1))
        assertNull(PictureSize.of(1.5, 1))
        assertNull(PictureSize.of(9000, 9000))
    }

    @Test fun readsOnlyAlreadyDisplayedTaskImages() {
        val id = "cindy-media://blobs/" + "a".repeat(64) + ".png"
        val answer = JSONObject("""{"images":[{"url":"$id","width":600,"height":800},
            {"url":"other","width":200,"height":100}]}""")
        val sizes = pictureSizes(answer, listOf(id))
        assertEquals(mapOf(id to PictureSize.of(600, 800)), sizes)
        val result = JSONObject().put("xdt_image_url", id).put("width", 900).put("height", 450)
        assertEquals(PictureSize.of(900, 450), pictureSizes(result.toString(), listOf(id), tool = true)[id])
        assertTrue(pictureSizes(result, emptyList(), tool = true).isEmpty())
    }

    @Test fun mediaMetadataFollowsTheCorrectImage() {
        val media = "22222222-2222-4222-8222-222222222222"
        val row = JSONObject("""{"id":"msg","seq":"2","createdAt":"2026-12-31","authorId":"a","author":{"kind":"human","name":"A"},
            "content":[{"type":"media","mediaId":"$media","width":1200,"height":800}]}""")
        val parsed = requireNotNull(row.chatLine("a", "room"))
        assertEquals(PictureSize.of(1200, 800), parsed.pictureSizes[media])
        assertEquals(1, parsed.pictureSizes.size)
    }
}
