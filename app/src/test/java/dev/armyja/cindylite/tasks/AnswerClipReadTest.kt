package dev.armyja.cindylite.tasks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

class AnswerClipReadTest {
    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun mp4Bytes(size: Int = 64): ByteArray =
        ByteArray(size) { (it % 127).toByte() }.apply { "ftyp".toByteArray().copyInto(this, 4) }

    private fun mp3Bytes(size: Int = 64): ByteArray =
        ByteArray(size) { (it % 127).toByte() }.apply { "ID3".toByteArray().copyInto(this, 0) }

    private fun wavBytes(size: Int = 64): ByteArray =
        ByteArray(size) { (it % 127).toByte() }.apply {
            "RIFF".toByteArray().copyInto(this, 0)
            "WAVE".toByteArray().copyInto(this, 8)
        }

    private fun oggBytes(size: Int = 64): ByteArray =
        ByteArray(size) { (it % 127).toByte() }.apply { "OggS".toByteArray().copyInto(this, 0) }

    private fun flacBytes(size: Int = 64): ByteArray =
        ByteArray(size) { (it % 127).toByte() }.apply { "fLaC".toByteArray().copyInto(this, 0) }

    private class FakeHost(
        val bytes: ByteArray,
        var mimeType: String,
        var fileUrl: String = "",
        val expectedWorkdir: String = "/work",
        val expectedRelPath: String = "clip.mp4",
        val expectedResolvedPath: String = "/work/clip.mp4"
    ) : TaskRpc {
        private val connection = UUID.randomUUID().toString()
        private val ticket = UUID.randomUUID().toString()
        val calls = mutableListOf<String>()
        var symlink = false
        var sizeOverride: Long? = null
        var mtime: Long = 100L
        var fileUrlMtime: Long = 100L
        var fileUrlOverride: String? = null
        var before: suspend (String) -> Unit = {}

        override suspend fun invoke(channel: String, args: JSONArray): Any {
            val req = args.getJSONObject(0)
            when (channel) {
                "fs:stat-path" -> {
                    calls.add("fs:stat-path")
                    before("fs:stat-path")
                    assertEquals(expectedResolvedPath, req.getString("path"))
                    return JSONObject().put("kind", "file").put("resolvedPath", expectedResolvedPath)
                }
                "file-browser:remote-op" -> {
                    val op = req.getString("op")
                    calls.add(op)
                    before(op)
                    assertEquals(expectedWorkdir, req.getString("workdir"))
                    assertEquals(expectedRelPath, req.getString("relPath"))
                    val reportedSize = sizeOverride ?: bytes.size.toLong()
                    return when (op) {
                        "stat" -> JSONObject()
                            .put("type", "file")
                            .put("relPath", expectedRelPath)
                            .put("size", reportedSize)
                            .put("mtimeMs", mtime)
                            .put("symlinkTarget", if (symlink) "other.mp4" else JSONObject.NULL)
                        "fileUrl" -> JSONObject()
                            .put("ok", true)
                            .put("size", reportedSize)
                            .put("mtimeMs", fileUrlMtime)
                            .put("url", fileUrlOverride ?: fileUrl)
                        else -> error("unexpected op $op")
                    }
                }
                "device-link:file-peer" -> {
                    val action = req.getString("action")
                    calls.add(action)
                    before(action)
                    return when (action) {
                        "caps" -> JSONObject().put("version", 1).put("streamTransport", true)
                        "stream-open" -> JSONObject().put("connection", connection)
                        "open" -> {
                            assertEquals(connection, req.getString("connection"))
                            if (fileUrl.isNotEmpty()) assertEquals(fileUrl, req.getString("url"))
                            JSONObject()
                                .put("ticket", ticket)
                                .put("size", sizeOverride ?: bytes.size.toLong())
                                .put("mimeType", mimeType)
                        }
                        "stream-read" -> {
                            val offset = req.getLong("offset").toInt()
                            val count = req.getInt("maxBytes")
                            if (offset >= bytes.size) ""
                            else Base64.getEncoder().encodeToString(
                                bytes.copyOfRange(offset, minOf(bytes.size, offset + count))
                            )
                        }
                        "close" -> JSONObject().put("ok", true)
                        else -> error("unexpected action $action")
                    }
                }
                else -> error("unexpected channel $channel")
            }
        }
    }

    @Test fun managedVideoAndAudioBlobsVerifyDigestAndStreamCleanly() = runTest {
        val video = mp4Bytes()
        val videoUrl = "cindy-media://blobs/${sha256(video)}.mp4"
        val videoHost = FakeHost(video, "video/mp4", fileUrl = videoUrl)
        val videoOut = ByteArrayOutputStream()
        videoHost.readAnswerClip("s1", "video", videoUrl, "/work", videoOut, { true }) { _, _ -> }
        assertArrayEquals(video, videoOut.toByteArray())
        assertEquals("close", videoHost.calls.last())

        val audioCases = listOf(
            mp3Bytes() to ("mp3" to "audio/mpeg"),
            wavBytes() to ("wav" to "audio/wav"),
            oggBytes() to ("ogg" to "audio/ogg"),
            flacBytes() to ("flac" to "audio/flac"),
            mp4Bytes() to ("m4a" to "audio/mp4")
        )
        for ((bytes, pair) in audioCases) {
            val (ext, mime) = pair
            val url = "cindy-media://blobs/${sha256(bytes)}.$ext"
            val host = FakeHost(bytes, mime, fileUrl = url)
            val out = ByteArrayOutputStream()
            host.readAnswerClip("s1", "audio", url, "/work", out, { true }) { _, _ -> }
            assertArrayEquals(ext, bytes, out.toByteArray())
            assertEquals("close", host.calls.last())
        }
    }

    @Test fun sameSessionHandlesWorkAndCrossSessionOrWrongKindAreRejectedBeforeRpc() = runTest {
        val audio = mp3Bytes()
        val audioRef = "XDT-AUDIO://sess-1/note_1.mp3"
        val normalizedAudioRef = "xdt-audio://sess-1/note_1.mp3"
        assertTrue(answerClipSourceValid("audio", audioRef))
        val audioHost = FakeHost(audio, "audio/mpeg", fileUrl = normalizedAudioRef)
        val audioOut = ByteArrayOutputStream()
        audioHost.readAnswerClip("sess-1", "audio", audioRef, null, audioOut, { true }) { _, _ -> }
        assertArrayEquals(audio, audioOut.toByteArray())

        val video = mp4Bytes()
        val videoRef = "xdt-image://sess-1/clip_1.mp4"
        val videoHost = FakeHost(video, "application/octet-stream", fileUrl = videoRef)
        val videoOut = ByteArrayOutputStream()
        videoHost.readAnswerClip("sess-1", "video", videoRef, null, videoOut, { true }) { _, _ -> }
        assertArrayEquals(video, videoOut.toByteArray())

        val invalid = listOf(
            "video" to "xdt-image://other-sess/clip_1.mp4",
            "video" to "xdt-audio://sess-1/note_1.mp3",
            "audio" to "xdt-video://sess-1/clip_1.mp4",
            "audio" to "xdt-audio://other-sess/note_1.mp3",
            "video" to "https://example.invalid/a.mp4",
            "audio" to "http://example.invalid/a.mp3",
            "audio" to "data:audio/mp3;base64,SUQz",
            "video" to "file:///tmp/a.mp4",
            "video" to "xdt-file://open?path=%2Fwork%2Fa.mp4",
            "video" to "cindy-remote-media://blobs/${"a".repeat(64)}.mp4",
            "audio" to "cindy-media://BLOBS/${"a".repeat(64)}.mp3",
            "video" to "/etc/passwd.mp4",
            "video" to "../escape.mp4",
            "audio" to ".mp3",
            "audio" to "dir.mp3/file",
            "audio" to "plain prose without media",
            "video" to "clip.pdf"
        )
        for ((kind, src) in invalid) {
            if (src.contains("://other-sess/")) {
                // Syntactic pre-check does not know the current session; readAnswerClip still rejects it.
                assertTrue(answerClipSourceValid(kind, src))
            } else {
                assertFalse("sourceInvalid $kind -> $src", answerClipSourceValid(kind, src))
            }
            val host = FakeHost(video, "video/mp4")
            val failure = runCatching {
                host.readAnswerClip("sess-1", kind, src, "/work", ByteArrayOutputStream(), { true }) { _, _ -> }
            }.exceptionOrNull()
            assertTrue("$kind -> $src", failure is IOException)
            assertTrue("no RPC for $kind -> $src", host.calls.isEmpty())
        }
        assertTrue(answerClipSourceValid("audio", "./clips/demo.mp3"))
        assertTrue(answerClipSourceValid("audio", "clips\\demo.mp3"))
        val managed = resolveAnswerClipSource("sess-1", "audio", "cindy-media://blobs/${sha256(audio)}.mp3", null)!!
        assertFalse(managed.toString().contains(sha256(audio)))
        assertFalse(managed.toString().contains("cindy-media"))
        val workspace = resolveAnswerClipSource("sess-1", "audio", "clips/demo.mp3", "/work")!!
        assertFalse(workspace.toString().contains("/work"))
        assertFalse(workspace.toString().contains("demo.mp3"))
    }

    @Test fun workspaceRelativePathRequiresStepByStepAuthAndBlocksSymlinksAndLimit() = runTest {
        val bytes = mp3Bytes(128)
        val validUrl = "xdt-file://open?path=%2Fwork%2Fclips%2Fdemo.mp3&baseDir=%2Fwork%2Fclips&maxBytes=${bytes.size}"
        val host = FakeHost(
            bytes = bytes,
            mimeType = "audio/mpeg",
            fileUrl = validUrl,
            expectedWorkdir = "/work/clips",
            expectedRelPath = "demo.mp3",
            expectedResolvedPath = "/work/clips/demo.mp3"
        )
        val out = ByteArrayOutputStream()
        host.readAnswerClip("s1", "audio", "./clips/demo.mp3", "/work", out, { true }) { _, _ -> }
        assertArrayEquals(bytes, out.toByteArray())
        assertEquals(
            listOf("fs:stat-path", "stat", "fileUrl", "caps", "stream-open", "open", "stream-read", "stream-read", "close"),
            host.calls
        )

        // Symlink refused by answerDownload before fileUrl / file-peer.
        val symlinkHost = FakeHost(bytes, "audio/mpeg", validUrl, "/work/clips", "demo.mp3", "/work/clips/demo.mp3")
            .apply { symlink = true }
        val symlinkError = runCatching {
            symlinkHost.readAnswerClip("s1", "audio", "clips/demo.mp3", "/work", ByteArrayOutputStream(), { true }) { _, _ -> }
        }.exceptionOrNull()
        assertTrue(symlinkError is IOException && symlinkError !is AudioFormat)
        assertFalse("fileUrl" in symlinkHost.calls)
        assertFalse("caps" in symlinkHost.calls)

        // Audio over MAX_AUDIO_BYTES fails with AudioLimit before fileUrl / file-peer.
        val hugeAudio = FakeHost(bytes, "audio/mpeg", validUrl, "/work/clips", "demo.mp3", "/work/clips/demo.mp3")
            .apply { sizeOverride = MAX_AUDIO_BYTES + 1 }
        assertTrue(runCatching {
            hugeAudio.readAnswerClip("s1", "audio", "clips/demo.mp3", "/work", ByteArrayOutputStream(), { true }) { _, _ -> }
        }.exceptionOrNull() is AudioLimit)
        assertFalse("fileUrl" in hugeAudio.calls)

        // Forged / mismatched fileUrl refused before file-peer.
        val badUrl = FakeHost(bytes, "audio/mpeg", validUrl, "/work/clips", "demo.mp3", "/work/clips/demo.mp3")
            .apply { fileUrlOverride = "xdt-file://open?path=%2Fother%2Fdemo.mp3&baseDir=%2Fother&maxBytes=${bytes.size}" }
        assertTrue(runCatching {
            badUrl.readAnswerClip("s1", "audio", "clips/demo.mp3", "/work", ByteArrayOutputStream(), { true }) { _, _ -> }
        }.exceptionOrNull() is IOException)
        assertFalse("caps" in badUrl.calls)

        // Modified mtime between stat and fileUrl refused.
        val changedHost = FakeHost(bytes, "audio/mpeg", validUrl, "/work/clips", "demo.mp3", "/work/clips/demo.mp3")
            .apply { fileUrlMtime = 101L }
        assertTrue(runCatching {
            changedHost.readAnswerClip("s1", "audio", "clips/demo.mp3", "/work", ByteArrayOutputStream(), { true }) { _, _ -> }
        }.exceptionOrNull() is IOException)
        assertFalse("caps" in changedHost.calls)

        // Revocation before metadata and between stat steps stops immediately.
        val deniedAtStart = FakeHost(bytes, "audio/mpeg", validUrl, "/work/clips", "demo.mp3", "/work/clips/demo.mp3")
        assertTrue(runCatching {
            deniedAtStart.readAnswerClip("s1", "audio", "clips/demo.mp3", "/work", ByteArrayOutputStream(), { false }) { _, _ -> }
        }.exceptionOrNull() is IOException)
        assertTrue(deniedAtStart.calls.isEmpty())

        var allowedMeta = true
        val deniedMidMeta = FakeHost(bytes, "audio/mpeg", validUrl, "/work/clips", "demo.mp3", "/work/clips/demo.mp3")
            .apply { before = { if (it == "fs:stat-path") allowedMeta = false } }
        assertTrue(runCatching {
            deniedMidMeta.readAnswerClip("s1", "audio", "clips/demo.mp3", "/work", ByteArrayOutputStream(), { allowedMeta }) { _, _ -> }
        }.exceptionOrNull() is IOException)
        assertEquals(listOf("fs:stat-path"), deniedMidMeta.calls)

        // fs:stat-path returning a file:// URI or mismatched resolvedPath refused before remote-op.
        val badStatPath = object : TaskRpc {
            val calls = mutableListOf<String>()
            override suspend fun invoke(channel: String, args: JSONArray): Any {
                calls.add(channel)
                return JSONObject().put("kind", "file").put("resolvedPath", "file:///work/clips/demo.mp3")
            }
        }
        val badStatError = runCatching {
            badStatPath.readAnswerClip("s1", "audio", "clips/demo.mp3", "/work", ByteArrayOutputStream(), { true }) { _, _ -> }
        }.exceptionOrNull()
        assertTrue(badStatError is IOException && badStatError !is AudioFormat)
        assertEquals(listOf("fs:stat-path"), badStatPath.calls)
    }

    @Test fun rejectsWrongMagicMimeDigestAndRevokedOrCancelledTransfer() = runTest {
        val badAudio = ByteArray(64) { 0x11 }
        val badAudioUrl = "cindy-media://blobs/${sha256(badAudio)}.mp3"
        val badMagic = FakeHost(badAudio, "audio/mpeg", fileUrl = badAudioUrl)
        assertTrue(runCatching {
            badMagic.readAnswerClip("s1", "audio", badAudioUrl, null, ByteArrayOutputStream(), { true }) { _, _ -> }
        }.exceptionOrNull() is AudioFormat)
        assertEquals("close", badMagic.calls.last())

        val valid = mp3Bytes()
        val goodUrl = "cindy-media://blobs/${sha256(valid)}.mp3"
        val badMime = FakeHost(valid, "image/png", fileUrl = goodUrl)
        assertTrue(runCatching {
            badMime.readAnswerClip("s1", "audio", goodUrl, null, ByteArrayOutputStream(), { true }) { _, _ -> }
        }.exceptionOrNull() is AudioFormat)
        assertEquals("close", badMime.calls.last())

        val wrongDigestUrl = "cindy-media://blobs/${"0".repeat(64)}.mp3"
        val badDigest = FakeHost(valid, "audio/mpeg", fileUrl = wrongDigestUrl)
        assertTrue(runCatching {
            badDigest.readAnswerClip("s1", "audio", wrongDigestUrl, null, ByteArrayOutputStream(), { true }) { _, _ -> }
        }.exceptionOrNull() is IOException)
        assertEquals("close", badDigest.calls.last())

        var allowed = true
        val revoked = FakeHost(valid, "audio/mpeg", fileUrl = goodUrl).apply {
            before = { if (it == "stream-read") allowed = false }
        }
        assertTrue(runCatching {
            revoked.readAnswerClip("s1", "audio", goodUrl, null, ByteArrayOutputStream(), { allowed }) { _, _ -> }
        }.exceptionOrNull() is IOException)
        assertEquals("close", revoked.calls.last())

        val started = CompletableDeferred<Unit>()
        val cancelled = FakeHost(valid, "audio/mpeg", fileUrl = goodUrl).apply {
            before = {
                if (it == "stream-read") {
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        val job = launch {
            cancelled.readAnswerClip("s1", "audio", goodUrl, null, ByteArrayOutputStream(), { true }) { _, _ -> }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals("close", cancelled.calls.last())
    }
}
