package dev.armyja.cindylite.ui

import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.im.chatLine
import dev.armyja.cindylite.tasks.PictureSize
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.PreviewImages
import dev.armyja.cindylite.tasks.RecentHistory
import dev.armyja.cindylite.tasks.TaskAttachment
import dev.armyja.cindylite.tasks.pictureSizes
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PictureFrameTest : LocalizedTest() {
    @Test fun lateDimensionsOutliveBytePressureButNeverRoomRemoval() {
        val cache = PreviewImages(maxBytes = 4)
        val room = RecentHistory.Key("owner", "cloud", "group/one")
        val file = TaskAttachment("img", "image/jpeg", ByteArray(4))
        val size = requireNotNull(PictureSize.of(300, 100))
        cache.put(room, "thumb/1", listOf(file))
        file.pictureSize = size
        cache.put(room, "2", listOf(file))
        assertTrue(cache[room, "thumb/1"].isEmpty())
        assertEquals(size, cache.bounds(room, "1"))
        assertNull(cache.bounds(room.copy(owner = "someone-else"), "1"))
        cache.trimDownloads()
        assertEquals(size, cache.bounds(room, "2"))
        cache.rememberBounds(room, "1", requireNotNull(PictureSize.of(1200, 400)))
        cache.put(room, "thumb/1", listOf(file))
        cache.trimDownloads()
        assertEquals(PictureSize.of(1200, 400), cache.bounds(room, "1"))
        cache.put(room, "thumb/3", listOf(file))
        cache.remove(room)
        listOf("1", "2", "3").forEach { assertNull(cache.bounds(room, it)) }
    }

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
            "content":[{"type":"media","mediaId":"$media","metadata":{"width":"1200","height":800}}]}""")
        val parsed = requireNotNull(row.chatLine("a", "room"))
        assertEquals(PictureSize.of(1200, 800), parsed.pictureSizes[media])
        assertEquals(1, parsed.pictureSizes.size)
        for (caption in listOf("", "caption", "long".repeat(600))) {
            val message = Message("m", "user", caption, 1, imageIds = listOf(media), pictureSizes = parsed.pictureSizes)
            val parts = buildList { addParts(message) }
            assertTrue(parts.isNotEmpty())
            assertEquals(PictureSize.of(1200, 800), parts.first().pictureSizes[media])
        }
    }

    @Test fun dimensionsStayBoundedAndDisappearOnRoomRemovalOrAccountChange() {
        val cache = PreviewImages()
        val room = RecentHistory.Key("owner", "a", "room")
        val other = room.copy(owner = "other")
        val size = requireNotNull(PictureSize.of(300, 100))
        repeat(257) { cache.rememberBounds(room, it.toString(), size) }
        assertNull(cache.bounds(room, "0"))
        assertNull(cache.bounds(room.copy(id = "other"), "1"))
        assertNull(cache.bounds(other, "1"))
        assertEquals(size, cache.bounds(room, "1"))
        cache.rememberBounds(other, "1", size)
        cache.remove(room)
        assertNull(cache.bounds(room, "1"))
        assertEquals(size, cache.bounds(other, "1"))
        cache.clear()
        assertNull(cache.bounds(other, "1"))
    }
}
