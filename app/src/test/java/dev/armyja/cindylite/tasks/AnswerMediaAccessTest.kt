package dev.armyja.cindylite.tasks

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.UUID

class AnswerMediaAccessTest {
    private val key = RecentHistory.Key("owner", "device", "task")
    private val blobA = "cindy-media://blobs/" + "a".repeat(64) + ".png"
    private val blobB = "cindy-media://blobs/" + "b".repeat(64) + ".webp"
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    )

    private fun cardBody(vararg lines: JSONObject): String = lines.joinToString("\n") { it.toString() }

    private fun op(seq: Int, id: String, kind: String, props: JSONObject, parent: String? = null) =
        JSONObject().put("seq", seq).put("version", 1).put("op", "create").put("id", id).put("kind", kind)
            .put("props", props).apply { if (parent != null) put("parent", parent) }

    @Test fun authorizesManagedAndRelativeWorkspaceImagesAndResolvesConditionalAndRepeatSources() {
        val body = cardBody(
            op(1, "root", "stack", JSONObject()),
            op(2, "pick", "select", JSONObject().put("default", "a").put("options", JSONArray()
                .put(JSONObject().put("value", "a").put("label", "A"))
                .put(JSONObject().put("value", "b").put("label", "B"))), "root"),
            op(3, "img", "image", JSONObject().put("src", JSONObject()
                .put("op", "if")
                .put("args", JSONArray()
                    .put(JSONObject().put("op", "eq").put("args", JSONArray().put(JSONObject().put("ref", "pick")).put("a")))
                    .put(blobA)
                    .put(blobB))), "root"),
            op(4, "ann", "annotate", JSONObject().put("src", "./docs/preview.png"), "root"),
            op(5, "rep", "repeat", JSONObject().put("items", JSONArray()
                .put(JSONObject().put("url", "shot-1.png"))
                .put(JSONObject().put("url", "shot-2.webp"))), "root"),
            op(6, "itemImg", "image", JSONObject().put("src", JSONObject().put("ref", "item.url")), "rep")
        )
        val card = requireNotNull(parseAnswerCard(body, streaming = false))
        assertEquals(body, card.source)
        assertTrue(cardAuthorizesMediaSource(card, "img", answerPictureKinds, blobA, emptyMap()))
        assertFalse(cardAuthorizesMediaSource(card, "img", answerPictureKinds, blobB, emptyMap()))
        assertTrue(cardAuthorizesMediaSource(card, "img", answerPictureKinds, blobB, mapOf("pick" to "b")))
        assertTrue(cardAuthorizesMediaSource(card, "ann", answerPictureKinds, "./docs/preview.png", emptyMap()))
        assertTrue(cardAuthorizesMediaSource(card, "itemImg", answerPictureKinds, "shot-1.png", emptyMap()))
        assertTrue(cardAuthorizesMediaSource(card, "itemImg", answerPictureKinds, "shot-2.webp", emptyMap()))
        assertFalse(cardAuthorizesMediaSource(card, "itemImg", answerPictureKinds, "shot-3.png", emptyMap()))
        assertFalse(cardAuthorizesMediaSource(card, "img", answerClipKinds, blobA, emptyMap()))
        assertFalse(cardAuthorizesMediaSource(card, "other", answerPictureKinds, blobA, emptyMap()))
    }

    @Test fun blocksFreeTextInputAndForgedSelectValuesInBothImageAndVideoSrc() {
        val body = cardBody(
            op(1, "root", "stack", JSONObject()),
            op(2, "userPath", "input", JSONObject().put("default", "docs/a.png"), "root"),
            op(3, "imgDirect", "image", JSONObject().put("src", JSONObject().put("ref", "userPath")), "root"),
            op(4, "imgConcat", "image", JSONObject().put("src", JSONObject()
                .put("op", "concat")
                .put("args", JSONArray().put("docs/").put(JSONObject().put("ref", "userPath")))), "root"),
            op(5, "vidConcat", "video", JSONObject().put("src", JSONObject()
                .put("op", "concat")
                .put("args", JSONArray().put("videos/").put(JSONObject().put("ref", "userPath")))), "root"),
            op(6, "condImg", "image", JSONObject().put("src", JSONObject()
                .put("op", "if")
                .put("args", JSONArray()
                    .put(JSONObject().put("ref", "userPath"))
                    .put(blobA)
                    .put(blobB))), "root"),
            op(7, "choice", "select", JSONObject().put("default", blobA).put("options", JSONArray()
                .put(JSONObject().put("value", blobA).put("label", "One"))), "root"),
            op(8, "choiceImg", "image", JSONObject().put("src", JSONObject().put("ref", "choice")), "root")
        )
        val card = requireNotNull(parseAnswerCard(body, streaming = false))
        assertFalse(cardAuthorizesMediaSource(card, "imgDirect", answerPictureKinds, "docs/a.png", emptyMap()))
        assertFalse(cardAuthorizesMediaSource(card, "imgConcat", answerPictureKinds, "docs/secret.png", mapOf("userPath" to "secret.png")))
        assertFalse(cardAuthorizesMediaSource(card, "vidConcat", answerClipKinds, "videos/secret.mp4", mapOf("userPath" to "secret.mp4")))
        // Free input used only as a branch condition still restricts output to declared literals.
        assertTrue(cardAuthorizesMediaSource(card, "condImg", answerPictureKinds, blobA, mapOf("userPath" to "1")))
        assertFalse(cardAuthorizesMediaSource(card, "condImg", answerPictureKinds, "secret.png", mapOf("userPath" to "secret.png")))
        // Select option allowlist rejects forged non-option values.
        assertTrue(cardAuthorizesMediaSource(card, "choiceImg", answerPictureKinds, blobA, mapOf("choice" to blobA)))
        assertFalse(cardAuthorizesMediaSource(card, "choiceImg", answerPictureKinds, blobB, mapOf("choice" to blobB)))
    }

    @Test fun rejectsHiddenCollapsedUnselectedIncompleteAndNewlineSourcesForBothImagesAndVideos() {
        val body = cardBody(
            op(1, "root", "stack", JSONObject()),
            op(2, "secret", "image", JSONObject().put("hidden", true).put("src", blobA), "root"),
            op(3, "fold", "details", JSONObject().put("default", false), "root"),
            op(4, "foldImg", "image", JSONObject().put("src", blobA), "fold"),
            op(5, "tabs", "tabs", JSONObject().put("default", "t1"), "root"),
            op(6, "t1", "stack", JSONObject(), "tabs"),
            op(7, "t2", "stack", JSONObject(), "tabs"),
            op(8, "img1", "image", JSONObject().put("src", blobA), "t1"),
            op(9, "img2", "image", JSONObject().put("src", blobB), "t2"),
            op(10, "nlImg", "image", JSONObject().put("src", "$blobA\n"), "root"),
            op(11, "nlVid", "video", JSONObject().put("src", "https://example.invalid/v.mp4\n"), "root")
        )
        val card = requireNotNull(parseAnswerCard(body, streaming = false))
        assertFalse(cardAuthorizesMediaSource(card, "secret", answerPictureKinds, blobA, emptyMap()))
        assertFalse(cardAuthorizesMediaSource(card, "foldImg", answerPictureKinds, blobA, emptyMap()))
        assertTrue(cardAuthorizesMediaSource(card, "foldImg", answerPictureKinds, blobA, mapOf("fold" to true)))
        assertTrue(cardAuthorizesMediaSource(card, "img1", answerPictureKinds, blobA, emptyMap()))
        assertFalse(cardAuthorizesMediaSource(card, "img2", answerPictureKinds, blobB, emptyMap()))
        assertTrue(cardAuthorizesMediaSource(card, "img2", answerPictureKinds, blobB, mapOf("tabs" to "t2")))
        assertFalse(cardAuthorizesMediaSource(card, "nlImg", answerPictureKinds, blobA, emptyMap()))
        assertFalse(cardAuthorizesMediaSource(card, "nlVid", answerClipKinds, "https://example.invalid/v.mp4", emptyMap()))
        assertNull(answerSource("$blobA\n"))
        assertNull(answerSource("https://example.invalid/v.mp4\r\n"))
        val partial = requireNotNull(parseAnswerCard(body + "\n", streaming = true))
        assertFalse(cardAuthorizesMediaSource(partial, "img1", answerPictureKinds, blobA, emptyMap()))
    }

    @Test fun workspaceImageResolverDelegatesToAnswerWorkspaceFileAndRejectsNonImages() {
        val ok = requireNotNull(resolveAnswerWorkspaceImage("/work/project", "./docs/filter.png"))
        assertEquals("/work/project/docs/filter.png", ok.fullPath)
        assertEquals("/work/project/docs", ok.parent)
        assertEquals("filter.png", ok.name)
        assertEquals("AnswerWorkspaceFile(redacted)", ok.toString())
        val win = requireNotNull(resolveAnswerWorkspaceImage("C:\\work\\project", "docs/filter.webp"))
        assertEquals("C:\\work\\project\\docs\\filter.webp", win.fullPath)
        assertEquals("C:\\work\\project\\docs", win.parent)

        val bad = listOf(
            "../secret.png", "docs/../a.png", "/etc/passwd.png", "~/a.png", "C:\\a.png",
            "file:///work/project/a.png", "https://example.invalid/a.png", "data:image/png;base64,AA==",
            "docs/a.svg", "docs/a.html", "docs/a.mp4", ".env", "docs/a.png?x=1", "docs/a.png#h",
            "docs%2fa.png", "docs\\a.png", "docs/a\u202eb.png", "docs//a.png", "docs/a.png\n"
        )
        for (src in bad) assertNull(src, resolveAnswerWorkspaceImage("/work/project", src))
        assertNull(resolveAnswerWorkspaceImage(null, "a.png"))
    }

    @Test fun scopedAnswerMediaRejectsForgedCardProvenanceEnforcesRevocationAndCrossSession() = runTest {
        val body = cardBody(
            op(1, "root", "row", JSONObject()),
            op(2, "img1", "image", JSONObject().put("src", blobA), "root"),
            op(3, "ext", "image", JSONObject().put("src", "https://example.invalid/x.png"), "root"),
            op(4, "vid", "video", JSONObject().put("src", "https://example.invalid/clip.mp4"), "root")
        ) + "\n"
        val realCard = requireNotNull(parseAnswerCard(body, streaming = false))
        val forgedNoSource = AnswerCard(realCard.roots, incomplete = false, source = null)
        val otherCard = requireNotNull(parseAnswerCard(
            cardBody(op(1, "root", "row", JSONObject()), op(2, "img1", "image", JSONObject().put("src", blobB), "root")) + "\n",
            streaming = false
        ))
        val address = AnswerAddress(key, "m1", 0)
        var history = listOf(Message("m1", "assistant", "```cindy-ui\n$body```", 1L))
        var active = true
        var fieldState = mapOf<String, Any>()
        var managedReads = 0
        var clipCalls = 0
        fun makeMedia(card: AnswerCard) = ScopedAnswerMedia(
            address = address,
            source = body,
            card = card,
            isSessionCurrent = { active },
            history = { history },
            fields = { fieldState },
            workdir = "/work/project",
            readManagedPicture = { url, _, check ->
                managedReads++
                assertTrue(check("task", url))
                TaskAttachment("a.png", "image/png", png)
            },
            readWorkspacePicture = { _, _, _ -> null },
            readClip = { kind, src, wd, out, check, _ ->
                clipCalls++
                assertEquals("video", kind)
                assertEquals("https://example.invalid/clip.mp4", src)
                assertEquals("/work/project", wd)
                assertTrue(check())
                assertTrue(check())
                out.write(byteArrayOf(1, 2, 3))
            }
        )

        // Forged card with missing source or mismatched source from another card is rejected.
        assertNull(makeMedia(forgedNoSource).picture("img1", blobA, thumbnail = true))
        assertNull(makeMedia(otherCard).picture("img1", blobB, thumbnail = true))
        assertEquals(0, managedReads)

        val media = makeMedia(realCard)
        assertNotNull(media.picture("img1", blobA, thumbnail = true))
        assertNotNull(media.picture("img1", blobA, thumbnail = true))
        assertEquals(2, managedReads)
        assertNull(media.picture("ext", "https://example.invalid/x.png", thumbnail = true))
        assertNull(media.picture("img1", blobB, thumbnail = true))
        assertEquals(2, managedReads)

        val out = ByteArrayOutputStream()
        media.play("vid", "video", "https://example.invalid/clip.mp4", out) { _, _ -> }
        assertEquals(1, clipCalls)
        assertArrayEquals(byteArrayOf(1, 2, 3), out.toByteArray())
        assertTrue(runCatching {
            media.play("vid", "audio", "https://example.invalid/clip.mp4", ByteArrayOutputStream()) { _, _ -> }
        }.exceptionOrNull() is IOException)

        // Revoked history / role swap / session switch immediately denies access.
        history = listOf(Message("m1", "user", "```cindy-ui\n$body```", 1L))
        assertNull(media.picture("img1", blobA, thumbnail = true))
        history = listOf(Message("m1", "assistant", "```cindy-ui\n$body```", 1L))
        active = false
        assertNull(media.picture("img1", blobA, thumbnail = true))
        assertTrue(runCatching {
            media.play("vid", "video", "https://example.invalid/clip.mp4", ByteArrayOutputStream()) { _, _ -> }
        }.exceptionOrNull() is IOException)
    }

    @Test fun readWorkspaceOriginalImageUsesAnswerDownloadAndVerifiesHeaderAndSizeLimit() = runTest {
        val ref = requireNotNull(resolveAnswerWorkspaceImage("/work/project", "docs/a.png"))
        val conn = UUID.randomUUID().toString()
        val ticket = UUID.randomUUID().toString()
        val url = "xdt-file://open?path=%2Fwork%2Fproject%2Fdocs%2Fa.png&baseDir=%2Fwork%2Fproject%2Fdocs&maxBytes=${png.size}"
        fun rpc(
            symlink: Any? = JSONObject.NULL,
            size: Int = png.size,
            payload: ByteArray = png,
            resolvedPath: String = ref.fullPath
        ) = TaskRpc { channel, args ->
            when (channel) {
                "fs:stat-path" -> JSONObject().put("kind", "file").put("resolvedPath", resolvedPath)
                "file-browser:remote-op" -> {
                    val req = args.getJSONObject(0)
                    when (req.getString("op")) {
                        "stat" -> JSONObject().put("type", "file").put("relPath", ref.name)
                            .put("size", size).put("mtimeMs", 42L).put("symlinkTarget", symlink)
                        "fileUrl" -> JSONObject().put("ok", true).put("size", size).put("mtimeMs", 42L)
                            .put("url", url)
                        else -> error("unexpected op")
                    }
                }
                "device-link:file-peer" -> {
                    val req = args.getJSONObject(0)
                    when (req.getString("action")) {
                        "caps" -> JSONObject().put("version", 1).put("streamTransport", true)
                        "stream-open" -> JSONObject().put("connection", conn)
                        "open" -> JSONObject().put("ticket", ticket).put("size", size)
                            .put("mimeType", "image/png").put("preview", false)
                        "stream-read" -> if (req.getLong("offset") == 0L)
                            Base64.getEncoder().encodeToString(payload) else ""
                        "close" -> JSONObject().put("ok", true)
                        else -> error("unexpected peer action")
                    }
                }
                else -> error("unexpected channel $channel")
            }
        }

        val ok = requireNotNull(rpc().readWorkspaceOriginalImage(ref) { true })
        assertEquals("a.png", ok.name)
        assertEquals("image/png", ok.mime)
        assertTrue(ok.receivedOriginal)
        assertArrayEquals(png, ok.bytes)

        assertNull(rpc(symlink = "/etc/passwd").readWorkspaceOriginalImage(ref) { true })
        assertNull(rpc(resolvedPath = "/other/a.png").readWorkspaceOriginalImage(ref) { true })
        assertNull(rpc(size = TaskAttachment.MAX_BYTES + 1).readWorkspaceOriginalImage(ref) { true })
        assertNull(rpc(payload = "<svg/>".toByteArray(), size = 6).readWorkspaceOriginalImage(ref) { true })
        assertNull(rpc().readWorkspaceOriginalImage(ref) { false })
    }
}
